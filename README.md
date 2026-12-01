# مشروع ZooKeeper – عنقود عالي التوفر + زبون يتحمّل الفشل

## 0) بنية المشروع

```
zookeeper-project/
├── README.md                      هذا الملف (الخطوات بالترتيب)
├── setup/install.sh               تثبيت JDK/Maven + تنزيل ZooKeeper + توليد إعدادات العنقود
├── scripts/cluster.sh             تشغيل/إيقاف/فحص/قتل العقد (بدون systemd)
├── scripts/install-systemd.sh     تسجيل كل عقدة كخدمة systemd (zookeeper@1..N)
├── scripts/run-client.sh          تشغيل الزبون
├── client/                        مشروع Maven (Java) – ZkFailoverClient.java
└── docs/theory_answers.docs         أجوبة الجزء النظري
```

## 1) تجهيز البيئة (WSL)

**1.1** تأكد أن لديك Ubuntu 22.04 أو 24.04 على WSL2 (من PowerShell): `wsl -l -v` (العمود VERSION يجب أن يكون 2).

**1.2 (اختياري – فقط إذا أردت أسلوب الخدمة systemd):** داخل Ubuntu:
```bash
sudo nano /etc/wsl.conf
```
أضف:
```
[boot]
systemd=true
```
ثم من PowerShell: `wsl --shutdown` وأعد فتح Ubuntu. تحقق: `ps -p 1 -o comm=` يجب أن تطبع `systemd`.

**1.3** انسخ المجلد إلى مجلد البيت داخل لينكس (وليس `/mnt/c/...` لتجنب البطء ومشاكل الصلاحيات):
```bash
cd ~
unzip /mnt/c/Users/<اسمك>/Downloads/zookeeper-project.zip   # أو انسخه بأي طريقة
cd zookeeper-project
chmod +x setup/*.sh scripts/*.sh
```
(إن لم يكن `unzip` موجودًا: `sudo apt install -y unzip`.)

## 2) التثبيت وتوليد العنقود
```bash
./setup/install.sh          # 3 عقد   (أو ./setup/install.sh 5)
```
ينفّذ: تثبيت JDK 17 وMaven ← تنزيل ZooKeeper والتحقق ← إنشاء `conf/nodeN/zoo.cfg` و`data/nodeN/myid` ← تنزيل اعتماديات الزبون.
**النتيجة المتوقعة** في النهاية: `Nodes: 3 | client ports: localhost:2181,localhost:2182,localhost:2183`.

## 3) تشغيل العنقود – اختر طريقة واحدة فقط (لا تجمع الطريقتين: منافذ متعارضة)

### الطريقة A – كخدمة systemd (الأقرب لعبارة "كخدمة")
```bash
./scripts/install-systemd.sh
systemctl status zookeeper@1 zookeeper@2 zookeeper@3 --no-pager
```
التحكم: `sudo systemctl stop|start|restart zookeeper@2` – وللسجلات: `journalctl -u zookeeper@1 -f`.

### الطريقة B – بسكربت (بدون systemd)
```bash
./scripts/cluster.sh start-all
```

## 4) التحقق من صحة العنقود
```bash
./scripts/cluster.sh status      # يعمل مع الطريقتين
```
**متوقع:** عقدة واحدة `leader` وعقدتان `follower`. (إن ظهرت `DOWN` انتظر 10 ثوانٍ وأعد المحاولة، ثم راجع `logs/nodeN/`.)

اختبار الاتساق والنسخ بين العقد:
```bash
./zookeeper/bin/zkCli.sh -server localhost:2181
  create /test "hello"
  quit
./zookeeper/bin/zkCli.sh -server localhost:2183
  get /test            # يجب أن يظهر hello من عقدة مختلفة = تم النسخ
  delete /test
  quit
```

## 5) تشغيل الزبون
افتح **Terminal جديد** (Ubuntu) في مجلد المشروع:
```bash
./scripts/run-client.sh
```
**متوقع:** رسالة `CONNECTED`، ثم `volunteered: created /election/c_...`، ثم `*** I AM THE LEADER ***`، ثم كل ثانيتين سطر:
`work OK | counter=N | role=LEADER | session=0x...`

> أول تشغيل قد يستغرق بعض الوقت لتنزيل Maven plugins.

## 6) اختبارات الفشل 
أبقِ الزبون يعمل في Terminal 1 واستخدم Terminal 2 للأوامر.

**السيناريو A – سقوط عقدة تابعة (follower):**
```bash
./scripts/cluster.sh status                    # حدّد عقدة follower
./scripts/cluster.sh crash 3                   # (الطريقة B)  أو: sudo systemctl kill -s KILL zookeeper@3 (الطريقة A)
```
متوقع: العمل مستمر دون انقطاع تقريبًا (وقد يظهر `DISCONNECTED` ثم `CONNECTED` إن كان الزبون متصلًا بتلك العقدة). `counter` يواصل الزيادة وبنفس `session` (الجلسة لم تنتهِ).

**السيناريو B – سقوط الـ Leader الخاص بـ ZooKeeper:**
```bash
./scripts/cluster.sh leader                    # يعرض رقم عقدة الـ leader
./scripts/cluster.sh crash <ذلك الرقم>
sleep 5; ./scripts/cluster.sh status           # ظهور leader جديد
```
متوقع: توقف قصير (ثوانٍ) في الزبون مع رسائل `DISCONNECTED` / `connection loss ... retrying`، ثم `CONNECTED` وعودة `work OK` – بنفس `session` وبدون فقدان القيمة. هذا يثبت التحمل: العنقود أعاد انتخاب قائد واستمر بما أنّ الأغلبية (2 من 3) متاحة.

أعد العقدة: `./scripts/cluster.sh start <رقم>` (أو `sudo systemctl start zookeeper@<رقم>`) وتأكد أنها عادت `follower`.

**السيناريو C – فشل زبون قائد وانتخاب بديل (خوارزمية الشرائح 17-19):** شغّل زبونين في Terminalين مختلفين. أحدهما `LEADER` والآخر `FOLLOWER`. أوقف الـ LEADER بـ `Ctrl+C`؛ يظهر في الآخر:
`watch fired: NodeDeleted on /election/c_...` ثم `*** I AM THE LEADER ***`.
(لمحاكاة انهيار بدون إغلاق نظيف: `pgrep -af ZkFailoverClient` ثم `kill -9 <PID>`؛ سيتأخر التبديل حتى انتهاء مهلة الجلسة ≈ 5 ثوانٍ.)

**السيناريو D – فقدان الأغلبية (للتوضيح في التقرير):** أوقف عقدتين من الثلاث. المتوقع: لا كورم ← الزبون يطبع `connection loss ... retrying` ولا يتقدّم. أعد تشغيل عقدة واحدة ← يعود العمل تلقائيًا. هذا يشرح لماذا نحتاج أغلبية.

## 7) الإيقاف والتنظيف
```bash
./scripts/cluster.sh stop-all                                       # الطريقة B
sudo systemctl disable --now zookeeper@1 zookeeper@2 zookeeper@3   # الطريقة A
```

## 8) أخطاء شائعة
| العرض | الحل |
|---|---|
| `Address already in use` | عقدة قديمة تعمل أو جمعت الطريقتين A وB: `./scripts/cluster.sh stop-all` وأوقف خدمات systemd |
| `status` يظهر `DOWN` | `tail -n 50 logs/node1/*.out` وتأكد من وجود `data/node1/myid` |
| `systemd is not PID 1` | نفّذ الخطوة 2.2 ثم `wsl --shutdown` |
| فشل تنزيل ZooKeeper | تحقق من الإنترنت أو غيّر `ZK_VERSION=3.9.x ./setup/install.sh` لإصدار موجود في archive.apache.org |
| `mvn` بطيء/فشل | أعد `./setup/install.sh` أو `cd client && mvn -B compile` |

## ملاحظة هندسية
العدّاد `/app/counter` يُحدَّث بتحديث متفائل (مع رقم الإصدار) ويُعاد المحاولة عند ConnectionLoss؛ لذا هو **متزايد ومتّسق** لكنه ليس "مرة واحدة بالضبط" (exactly-once): قد تُحسب زيادة ضاعت إشعارها بسبب انقطاع، وهذا سلوك طبيعي موثّق في ZooKeeper.
