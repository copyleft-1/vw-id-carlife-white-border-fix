# 技术笔记

本文记录 `carlife-border-fix` 的实现依据。所有数据来自实车探针，版本为 ID.3 / 车机软件 2976 / HMI `MIBHMI-STD-H48.6728.13`。其他版本仅可作参考，不可当结论。

---

## 1. HMI 的基本结构

车机 UI 不是 web、不是 QML、也不是 Flutter，是一套 Java 自绘 widget 框架：

- 主类 `de.vw.mib.MIBMain`
- JVM：`/lge/hmi/jvm/bin/java`，随车自带 `lib/tools.jar`（约 7.9 MB）——这是能做 Attach 的前提
- 主 HMI jar：`/vw/hmi/jar/MIBHMI-STD-H48.6728.13-bin.jar`（约 54 MB），通过 `-Xbootclasspath/a` 加载
- 启动参数里还有 `-Xverify:none` 与 `-XX:CompressedSharedArchiveFile=/var/lib/hmi/classes.jza`
- 进程命令行含 `de.vw.mib.installation`，这是定位 pid 的锚点

因为主 jar 在 bootclasspath 上，它的类由**启动类加载器**加载，`Class.getClassLoader()` 返回 `null`。这一点在写探针时很关键：第一次实现把 `null` 当成"没找到 HMI 类加载器"，直接报 `error=no_hmi_classloader`。**`null` 是合法状态，代表 bootstrap loader。**

分区情况（影响安装位置选择）：

| 分区 | 读写 | 容量 |
|---|---|---|
| `/`、`/usr` | 只读 | — |
| `/vw` | 可写 | 2.7 G，实测剩 2.1 G |
| `/data` | 可写 | 992 M，实测剩 731 M |
| `/lge/app_rw` | 可写 | 本方案安装位置 |
| `/tmp` | tmpfs | 2.8 G |

选 `/lge/app_rw` 的原因：它是应用可写区，本就是给这类外挂程序用的，且不占 `/data` 那 731 M。

---

## 2. widget 树证据

下表摘自 CarLife 正在显示时的完整 dump（原始文件 32,824 字节）。

| 节点 | 类 | bounds | visible |
|---|---|---|---|
| `CARLIFE_MAIN` | `de.vw.mib.widgets.View` | `0,0,1365,700` | true |
| `Canvas_Container` | `de.vw.mib.widgets.Container` | `0,0,1365,700` | — |
| `Canvas` | `de.vw.mib.widgets.Canvas` | `2,28,1354,666` | true |
| `CanvasMask` | — | — | false |
| `Carlife_Blackscreen` | — | — | false |
| `AppConnectBackground` | — | `0,0,1029,580` | pvis=false |

`Canvas` 的属性：

```text
get_borderImage        = ScaleImage[imageId=1772, insets=40,40,40,40]
get_borderImageColor   = 0xff,0xff,0xff,0xff
get_borderImageMode    = 0
get_borderImagePadding = -12,-12,-12,-12
```

解读：

- `imageId=1772` 是一张九宫格描边图，`insets=40` 表示四边各取 40px 做边角，中间拉伸
- 颜色 `0xffffffff` 是纯白，不透明
- `borderImageMode = 0` 表示"绘制 border image"。设成 `-1` 表示完全不绘制
- `borderImagePadding = -12` 让描边向内收 12px，正好压在视频画面边缘内侧，所以看起来像"框住画面"

`Canvas` 的 bounds 是 `2,28,1354,666`，比 `CARLIFE_MAIN` 的 `0,0,1365,700` 各边内缩，这与"灰白色圆角描边框贴着画面边缘、不完全贴屏边"的观感吻合。

**这个 Canvas 只在 App-Connect desktop 活着时存在。** 退出投屏时整个 widget 子树销毁，重新进入时重建为新对象——这就是必须常驻监控的根本原因。

---

## 3. 为什么只能轮询（已证伪的信号源）

尝试过三种"手机来了"的触发信号，前两种都失败：

### 3.1 USB 设备数变化

```sh
ls /sys/bus/usb/devices | grep -c -- '-'
```

空载基线 6，插上手机变 9，拔掉回 8。**只对有线有效**，无线 CarLife 完全不触发。第一版 agent 就是靠这个，用户反馈"有线能消，无线没反应"。

### 3.2 DHCP 租约文件

`/data/lge/wlan/dhcpd.leases` 内容变化作为信号。实测失败：

- 手机断开 WiFi 再连上，文件 **md5 完全不变**：`d02552f12d50d6328ce71b6a2f2a3382`
- mtime 仍是之前的 04:32:18
- 原因是 dhcpd 认为旧租约还在有效期内，直接续用，不重写文件

租约文件里能看到两台设备（`binding state active`）：一台笔记本、一台手机，各自一行。数量变化只在真正新增/过期时发生，重连不触发。

### 3.3 蓝牙 / hostapd 事件

`btapp`（pid 3916）管理蓝牙，监听 `0.0.0.0:13337`；`org.bluez` 是 `(activatable)` 未激活；`hciconfig -a` 输出为空。`hostapd_cli` 不存在，`iwconfig` 不存在。拿不到可用的关联/断开事件流。

### 3.4 结论

这台车机上没有可靠的、覆盖有线和无线的"投屏即将出现"事件。**只能轮询。**

好在 widget 树不大（首页 `visited=692`），反射缓存之后单次扫描足够便宜，见下节。

---

## 4. 反射缓存与性能

第一版每次扫描都用 `getMethods()` 遍历 + 按名字线性查找，单次估计 10ms 量级。改成按 `类名#方法名/参数个数` 缓存 `Method` 对象（用 `MISSING` 哨兵标记"确实不存在"，避免每次重复查找）后：

| 版本 | 周期 | 实测单次扫描 |
|---|---|---|
| probe7 | 300 ms | `lastCost=1025us`（约 1.0 ms）|
| probe8 | 100 ms | `avgCost=1262us` ~ `1622us`（约 1.3–1.6 ms）|

按 100ms 周期、1.3ms 耗时算，UI 线程占用约 **1.3%**。

界面切换瞬间会冲高，实测峰值：

```text
23222us  18466us  16535us  16432us  15548us  14784us  14675us  14007us
```

即 14–23ms，超过一帧（16.7ms）的边缘。表现为切换时可能有一帧抖动，不影响功能。

**这也解释了另一个现象**：有用户报告开机后第一次挂倒挡会看到"正在启动 APP"提示一闪。但时间线可以排除与本方案的关系——该用户在安装 border-fix 之前、改灯光精灵那天就见过这个提示。属车机应用冷启动固有行为。

---

## 5. Attach 机制

流程很短：

```sh
/lge/hmi/jvm/bin/java -cp /lge/hmi/jvm/lib/tools.jar:<dir>/attach-loader.jar \
    carplay.loader.AttachLoader \
    --pid <hmi-pid> \
    --agent <dir>/border-fix.jar \
    --options "log=<dir>/agent.log"
```

`AttachLoader` 做的事就是：

```java
VirtualMachine vm = VirtualMachine.attach(pid);
vm.loadAgent(jarPath, options);
vm.detach();
```

### 5.1 为什么 agent 里不能引用 de.vw.mib 类

agent jar 由独立的 `URLClassLoader` 加载，看不见 bootclasspath 上的 HMI 类。所以 agent 只能用 `Class.forName(name, false, loader)` 拿到 `Class` 对象，再全部走反射。

同理，`border-fix.jar` 在编译时**不能**有 `de.vw.mib.*` 的 import，否则打包时就链接失败。

### 5.2 类名和 jar 路径的复用陷阱

JVM 里一个类一旦被加载过，再次 attach 会**复用旧类**，不会重新定义。表现是：改了代码、换了 jar，attach 上去日志里还是老行为。

规避方式：每换一版实现就换包名。本项目历史上有 `probe` / `probe2` / `probe4` … `probe11` 一系列包名，就是这个原因。

比这更隐蔽的是**同一个 jar 路径**。第二次对一个 JVM attach 同一个路径（哪怕文件已经被覆盖成新内容），类加载器会沿用缓存里的旧 jar 句柄，读不到新类。此时的表现极其误导：`agent.log` 一个字节都没有，连静态初始化块里的日志都不出现，attach 侧只报一句 `Agent JAR loaded but agent failed to initialize`。实测排查了十几分钟，换一个新文件名当场恢复。

所以换版本时，**包名和文件名两样一起换**。

判断方法：接入一段静态初始化代码，往固定文件写一个 marker。marker 没出现 = 类根本没被初始化，属于加载层问题（包名或路径缓存）；marker 出现但 `agentmain` 没日志 = 逻辑层问题。

### 5.3 找 UI 线程

改 widget 属性必须在 UI 线程上做。做法是从 `ServiceManager.eventDispatcher` 取事件分发器，`invoke(Runnable)` 投递，再用 `CountDownLatch` 等最多 8 秒。

有两个必须注意的点：

1. 这个静态字段**会先被填上一个占位对象**，之后才换成真正的 dispatcher，两个时刻都在开机第 8～9 秒前后。只判 null 会锁在假对象上。必须校验目标类上确实存在参数类型可接受 `Runnable` 的 `invoke` 方法。
2. 真正的 dispatcher 实现类是 `de.vw.mib.event.internal.dispatcher.k`，**类本身是包私有的**。`invoke` 虽是 public，跨包反射调用仍抛 `IllegalAccessException`，必须 `setAccessible(true)`。

`ServiceManager` 有两个候选类名，按顺序试：

- `de.vw.mib.widgets.internal.ServiceManager`
- `de.vw.mib.asl.framework.internal.framework.ServiceManager`

### 5.4 找 widget 树根

```text
bundleContext.getServiceReference("de.vw.mib.desktop.DesktopManager")
  -> getService(ref)
  -> getScreen()
```

拿到 `screen` 后按 `ContainerModel.getChildren()` 递归。用 `IdentityHashMap` 去重防止环。

---

## 6. 开机时序：为什么最后不用 sleep 45

### v8 的时序（实测）

```text
开机            04:09:04
boot.sh 起跑     04:09:04（hook 里立即被调用）
HMI 进程出现     04:09:06（after 0x2s，即第一轮就命中）
sleep 45         04:09:06 -> 04:09:51
注入完成        04:09:51  installed ok (try 0)
```

第二次冷启动（换 probe8 后）：开机 `04:32:12`，`hmi pid=2926 after 0x2s`，同样 try 0 成功。

**为什么当时要 45 秒**：HMI 进程出现 ≠ widget 框架就绪。v8 的 `agentmain` 如果拿不到 `eventDispatcher`，直接 `return`，**不常驻**。所以 boot 脚本只能死等，赌它起来了。

**代价**：冷启动后前 47 秒里，agent 根本不在内存中。如果车主在这段时间进了 CarLife，框就一直亮着，直到第 47 秒注入后才被改掉。

实车反馈证实了这个推断：「重启车机，进 CarLife，框有十几秒才消失。」用户的重启后操作正好落在这个窗口内。

### 早注入本身没问题，但 v9 实现错了

思路是对的：`agentmain` 不再因为等不到 dispatcher 就退出，无条件启动 daemon 线程，循环里每 200ms 重试，`boot.sh` 的 `sleep 45` 降到 `sleep 6`。

但 v9 实车冷启动直接失败，暴露了两个缺陷，都值得记下来。

**缺陷一：dispatcher 字段会先有一个假的。**

`ServiceManager.eventDispatcher` 在开机第 8.6 秒已经不是 null，但那个对象不是真正的 dispatcher，类上没有 `invoke(Runnable)`。v9 只判 null，一看到非 null 就锁定 `ed`，此后每 100ms 都在这个错误对象上找方法、找不到、写一行 `error=no_dispatcher_invoke` 就返回。一次冷启动刷了五千多行，而扫描一次都没真正跑过。

修复：`resolveDispatcher()` 必须校验目标类上确实存在参数类型可接受 `Runnable` 的 `invoke`，不满足就返回 null 继续等。

**缺陷二：真正的 dispatcher 类是包私有的。**

实际类型是 `de.vw.mib.event.internal.dispatcher.k`，类本身不是 public。`invoke` 方法虽然声明为 public，跨包调用仍然抛 `IllegalAccessException`。v8 当年做了 `setAccessible(true)`，重写时漏掉了；因为缺陷一让 v9 根本走不到这一步，这个缺陷一直藏着。

修复：取到 Method 后 `setAccessible(true)`，并缓存下来避免每轮重查。

### 现在的时序（v11，实测）

```text
10:43:40  开机 / boot.sh 起跑
10:43:42  hmi pid=2919（after 0x2s）
10:43:47  installed loader=bootstrap（sleep 6）
10:43:55  dispatcher ready after 8224ms
10:45:02  set mode 0 -> -1 changed=1（车主点开 CarLife）
```

注入点在第 7 秒，dispatcher 在第 15 秒就绪。而 HMI 界面在第 15 秒还没画完，车主不可能已经点开 CarLife——所以冷启动后那段"框亮着"的窗口在实操中已经不成立。

日志里 `after` 和 `since agent start` 在 v11 中是同一个数，因为计时从 agent 启动那一刻就开始了。

**为什么不能再快**：瓶颈在 HMI 自身的 OSGi 启动。dispatcher 可用之前没有 UI 线程可以投递任务，任何 agent 都改不了 widget。想再快只能干预 HMI 启动顺序，那是把车机搞成循环重启的老路，不做。

**日志陷阱**：早期版本用 `tail -n 40 agent.log | grep -q watching` 判断成功。问题在于 `agent.log` 跨开机保留，上一次开机的 `watching` 行会让本次误判成功。现在改成：开机先把 `agent.log` 归档为 `.1`，再清空，用 `BASE=$(wc -l < ...)` 记录起始行号，只看 `tail -n +$((BASE+1))` 的新增行。

`watching` 在循环一开头就写，此时 dispatcher 可能还没就绪。所以 `boot.sh` 判定"注入成功"只代表 agent 已在内存常驻，不代表已经开始扫描。

---

## 7. 运行时调参

`scan.ms` 文件（默认不存在 = 100ms）：

```sh
echo 200 > /lge/app_rw/borderfix/scan.ms
```

agent 主循环每轮比对 mtime，变了就重读。范围建议 50–1000。

- 调到 200–300：省一点 CPU，代价是重连投屏时框可能露 0.2–0.3 秒
- 调到 50：更快，但意义不大，100ms 已经看不到

**测试完记得删掉**，否则下次开机会读到这个值：

```sh
rm -f /lge/app_rw/borderfix/scan.ms
```

---

## 8. 一次开机标记

`/tmp/borderfix.done` 是"本次开机已成功注入"的标记。`/tmp` 是 tmpfs，重启即清空，天然按开机生效。

作用：`boot.sh` 可能被 hook 调用多次（有些 hook 会被多个入口触发），有标记就不会重复注入。

副作用：如果某次开机 `boot.sh` 失败（例如 attach 12 次都没成功），标记不写，但也不会自动重试——只能等下次开机。这是有意的，避免在已经半死的 HMI 上反复 attach 加重问题。

---

## 9. 源码与编译

`assets/agent/src/` 下三个文件：

- `BorderFix.java` → `border-fix.jar`（`Agent-Class: probe8.BorderFix`）
- `BorderProbe.java` → `probe-readonly.jar`（`Agent-Class: probe2.BorderProbe`）
- `AttachLoader.java` → 与 `attach-loader.jar` 功能等价的自写实现

编译（JDK 8，无需任何 classpath）：

```sh
javac -source 8 -target 8 -encoding UTF-8 -d classes src/BorderFix.java
jar cfm border-fix.jar MANIFEST.MF -C classes .
```

`MANIFEST.MF` 至少要有：

```text
Manifest-Version: 1.0
Agent-Class: probe8.BorderFix
Can-Redefine-Classes: false
Can-Retransform-Classes: false
```

`Can-Redefine-Classes` 和 `Can-Retransform-Classes` 必须是 `false`。本方案只用反射改对象属性，不需要也无法重定义类；开着反而给人一种"能改字节码"的错觉，容易误导后来者去尝试那条把车机搞重启两次的路。

---

## 10. 字符编码与语言环境

车机是 aarch64 Linux，`sh` 是 busybox 风格。写脚本时注意：

- 所有脚本用 **LF** 换行，CRLF 会报 `\r: not found`
- 不要依赖 `bash` 特性（`[[ ]]`、数组、`local` 之外的扩展）
- `awk '{print $1}'` 在远程 `sh -c` 里要正确转义 `$1`
- 文件写入用 `ssh 'cat > file' < local` 比 `scp` 稳：新版 OpenSSH 的 `scp` 默认走 SFTP，在部分车机上会 `Connection closed`；老版 scp 可用但要加 `-O`