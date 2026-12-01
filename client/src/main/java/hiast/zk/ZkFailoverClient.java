package hiast.zk;

import org.apache.zookeeper.CreateMode;
import org.apache.zookeeper.KeeperException;
import org.apache.zookeeper.WatchedEvent;
import org.apache.zookeeper.Watcher;
import org.apache.zookeeper.ZooDefs;
import org.apache.zookeeper.ZooKeeper;
import org.apache.zookeeper.data.Stat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * ZooKeeper client that survives the failure of ensemble nodes.
 *
 * What it demonstrates:
 *  1. Connects with a connection string that lists ALL ensemble servers; when the server it is
 *     attached to dies, the ZooKeeper library reconnects to another one with the SAME session.
 *  2. Operations that fail with ConnectionLoss are retried; a SessionExpired triggers a brand
 *     new session and a re-registration.
 *  3. Leader election (as in the course slides): each client creates an EPHEMERAL_SEQUENTIAL
 *     znode under /election; the smallest sequence number is the leader; every other client
 *     watches only its predecessor (no herd effect).
 *  4. Keeps doing useful work (increments /app/counter every 2 s) during the failure.
 */
public class ZkFailoverClient implements Watcher {

    private static final String ELECTION = "/election";
    private static final String APP = "/app";
    private static final String COUNTER = "/app/counter";
    private static final String PREFIX = "c_";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final String connectString;
    private final int sessionTimeoutMs;
    private final String clientId = UUID.randomUUID().toString().substring(0, 8);

    // Single thread for all blocking ZooKeeper work triggered by events:
    // never block inside process(), it runs on ZooKeeper's event thread.
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "zk-worker");
        t.setDaemon(true);
        return t;
    });

    private volatile ZooKeeper zk;
    private volatile CountDownLatch connected = new CountDownLatch(1);
    private volatile String myZnode;      // full path of my election znode
    private volatile boolean leader;

    private interface Op<T> {
        T run() throws KeeperException, InterruptedException;
    }

    public ZkFailoverClient(String connectString, int sessionTimeoutMs) {
        this.connectString = connectString;
        this.sessionTimeoutMs = sessionTimeoutMs;
    }

    // ------------------------------------------------------------------ logging
    private void log(String msg) {
        synchronized (System.out) {
            System.out.println("[" + LocalTime.now().format(TS) + "][client " + clientId + "] " + msg);
        }
    }

    // ------------------------------------------------------------------ connection
    private synchronized void connect() throws IOException, InterruptedException {
        connected = new CountDownLatch(1);
        zk = new ZooKeeper(connectString, sessionTimeoutMs, this);
        if (!connected.await(15, TimeUnit.SECONDS)) {
            try {
                zk.close();
            } catch (InterruptedException e) {
                throw e;
            }
            throw new IOException("could not connect to any server in: " + connectString);
        }
    }

    private void connectWithRetry() throws InterruptedException {
        while (true) {
            try {
                connect();
                return;
            } catch (IOException e) {
                log("connect failed (" + e.getMessage() + "), retrying in 2 s...");
                Thread.sleep(2000);
            }
        }
    }

    /** Connection-state events + watches on the election znodes. */
    @Override
    public void process(WatchedEvent event) {
        if (event.getType() == Event.EventType.None) {
            switch (event.getState()) {
                case SyncConnected:
                    log("CONNECTED to the ensemble (initial connection or re-connection to another server)");
                    connected.countDown();
                    break;
                case Disconnected:
                    log("DISCONNECTED - server unreachable. The session is still valid; the client is "
                            + "trying the other servers of the connection string...");
                    break;
                case Expired:
                    log("SESSION EXPIRED - ephemeral znodes are gone; a new session is required");
                    worker.submit(this::recoverFromExpiry);
                    break;
                default:
                    break;
            }
            return;
        }
        String path = event.getPath();
        if (path != null && path.startsWith(ELECTION)) {
            log("watch fired: " + event.getType() + " on " + path);
            worker.submit(this::electSafely);
        }
    }

    // ------------------------------------------------------------------ retry helper
    /** Retries while the connection is lost; other exceptions (e.g. SessionExpired) propagate. */
    private <T> T retry(Op<T> op) throws KeeperException, InterruptedException {
        while (true) {
            try {
                return op.run();
            } catch (KeeperException.ConnectionLossException e) {
                log("connection loss during operation - waiting for re-connection, then retrying...");
                Thread.sleep(1000);
            }
        }
    }

    // ------------------------------------------------------------------ setup of znodes
    private void createIfAbsent(String path, String data) throws KeeperException, InterruptedException {
        try {
            retry(() -> zk.create(path, data.getBytes(StandardCharsets.UTF_8),
                    ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.PERSISTENT));
        } catch (KeeperException.NodeExistsException ignored) {
            // already there (created by another client or by a retried create)
        }
    }

    private void ensureBasePaths() throws KeeperException, InterruptedException {
        createIfAbsent(ELECTION, "");
        createIfAbsent(APP, "");
        createIfAbsent(COUNTER, "0");
    }

    // ------------------------------------------------------------------ leader election
    private String findMyZnode() throws KeeperException, InterruptedException {
        List<String> children = retry(() -> zk.getChildren(ELECTION, false));
        for (String child : children) {
            try {
                byte[] data = retry(() -> zk.getData(ELECTION + "/" + child, false, null));
                if (clientId.equals(new String(data, StandardCharsets.UTF_8))) {
                    return ELECTION + "/" + child;
                }
            } catch (KeeperException.NoNodeException ignored) {
                // vanished between getChildren and getData
            }
        }
        return null;
    }

    private String volunteer() throws KeeperException, InterruptedException {
        while (true) {
            try {
                String path = zk.create(ELECTION + "/" + PREFIX, clientId.getBytes(StandardCharsets.UTF_8),
                        ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.EPHEMERAL_SEQUENTIAL);
                log("volunteered: created " + path);
                return path;
            } catch (KeeperException.ConnectionLossException e) {
                // The create may or may not have been applied: look for it before retrying,
                // otherwise we could end up with two candidates for the same client.
                String found = findMyZnode();
                if (found != null) {
                    log("volunteer: my znode already exists: " + found);
                    return found;
                }
                log("connection loss while volunteering - retrying...");
                Thread.sleep(1000);
            }
        }
    }

    private void elect() throws KeeperException, InterruptedException {
        while (true) {
            if (myZnode == null) {
                myZnode = volunteer();
            }
            List<String> children = new ArrayList<>(retry(() -> zk.getChildren(ELECTION, false)));
            Collections.sort(children);
            String mine = myZnode.substring(ELECTION.length() + 1);
            int idx = children.indexOf(mine);

            if (idx < 0) {            // my znode vanished -> register again
                log("my znode " + myZnode + " no longer exists - volunteering again");
                myZnode = null;
                continue;
            }
            if (idx == 0) {
                if (!leader) {
                    log("*** I AM THE LEADER *** (" + myZnode + ")");
                }
                leader = true;
                return;
            }
            leader = false;
            String predecessor = children.get(idx - 1);
            Stat stat = retry(() -> zk.exists(ELECTION + "/" + predecessor, this));
            if (stat == null) {       // predecessor died between the two calls -> re-evaluate
                continue;
            }
            log("follower (" + myZnode + "), watching predecessor " + predecessor);
            return;
        }
    }

    private void electSafely() {
        try {
            elect();
        } catch (KeeperException.SessionExpiredException e) {
            log("session expired during election (recovery will run)");
        } catch (KeeperException e) {
            log("election error: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void recoverFromExpiry() {
        leader = false;
        myZnode = null;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                try {
                    zk.close();
                } catch (Exception ignored) {
                    // old handle is dead anyway
                }
                connectWithRetry();
                ensureBasePaths();
                elect();
                log("recovered with a new session");
                return;
            } catch (KeeperException e) {
                log("recovery failed (" + e + "), retrying in 2 s...");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ------------------------------------------------------------------ the "work"
    /** Read-modify-write with optimistic locking (versioned setData). */
    private long incrementCounter() throws KeeperException, InterruptedException {
        while (true) {
            Stat stat = new Stat();
            byte[] data = zk.getData(COUNTER, false, stat);
            long next = Long.parseLong(new String(data, StandardCharsets.UTF_8)) + 1;
            try {
                zk.setData(COUNTER, Long.toString(next).getBytes(StandardCharsets.UTF_8), stat.getVersion());
                return next;
            } catch (KeeperException.BadVersionException e) {
                // another client updated it first -> read again
            }
        }
    }

    private void start() throws KeeperException, InterruptedException {
        log("starting; connect string = " + connectString);
        connectWithRetry();
        ensureBasePaths();
        elect();
    }

    private void runWorkLoop() throws InterruptedException {
        while (true) {
            try {
                long n = retry(this::incrementCounter);
                log(String.format("work OK | counter=%d | role=%s | session=0x%x",
                        n, leader ? "LEADER" : "FOLLOWER", zk.getSessionId()));
            } catch (KeeperException.SessionExpiredException e) {
                log("work: session expired, waiting for the new session...");
            } catch (KeeperException e) {
                log("work: ZooKeeper error " + e);
            }
            Thread.sleep(2000);
        }
    }

    private void close() {
        try {
            if (zk != null) {
                zk.close();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "error");
        String connect = args.length > 0 && !args[0].isBlank()
                ? args[0] : "localhost:2181,localhost:2182,localhost:2183";
        ZkFailoverClient client = new ZkFailoverClient(connect, 5000);
        Runtime.getRuntime().addShutdownHook(new Thread(client::close));
        client.start();
        client.runWorkLoop();
    }
}
