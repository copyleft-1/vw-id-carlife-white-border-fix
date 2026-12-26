---
name: VW MEB CarLife Border Fix
description: 在已取得 root SSH 的大众 MEB 平台车机（ID.3 / ID.4 / ID.6 / ID.7）上，去掉 CarLife 投屏画面外面那圈灰白色圆角描边框，使其与 CarPlay 的干净画面一致。做法是通过 JDK Attach 向运行中的 HMI JVM 注入一个纯反射常驻 agent，把 widget 树里 `de.vw.mib.widgets.Canvas` 的 `borderImageMode` 改为 -1，不修改任何只读分区、不改固件、不重启 HMI 服务，注入后每 100ms 复检一次以适应投屏重连时装修建。包含只读诊断、安装、开机自启挂载、验证、排障和回滚。已在 ID.3 / 车机软件 2976 / HMI 构建 H48.6728.13 / 1365×700 中控上实车验证通过。用户提到 CarLife 灰白色圆角描边框、投屏灰白色圆角描边、CarLife 外框、CarPlay 没有框、2976 车机美化时使用。前提是车机 root SSH 已可用；本技能不包含获取 root、提权、越狱或刷机。
---

# VW MEB CarLife Border Fix

去掉 CarLife 投屏外圈那层灰白色圆角描边框。

## 0. 先决条件

缺一不可，不满足就停止，不要试图在本技能里补权限：

- 车机 root SSH 已可用，且能免交互执行 `ssh "$CAR_HOST" true`。
- 车型为大众 MEB 平台（ID.3 / ID.4 / ID.6 / ID.7）。**实测版本：车机软件 2976，HMI 构建 `MIBHMI-STD-H48.6728.13`，中控 1365×700。** 其他版本必须先跑第 3 节的诊断。
- 车机上存在 `/lge/hmi/jvm/bin/java` 与 `/lge/hmi/jvm/lib/tools.jar`。缺任一则本方案不适用。
- `/lge/app_rw` 可写。
- 车辆停在安全位置，12V 电量充足；开机自启需要重启车机才生效。
- 已向车主说明：本方案会在车机上新建一个目录、注入一个 Java agent，可用 `scripts/uninstall.sh` 回滚。

先设置环境变量，后续命令都用它：

```sh
export CAR_HOST=root@<车机IP>
export REMOTE_DIR=/lge/app_rw/borderfix
```

`CAR_HOST` 不要写死进分享包，每位车主填自己的车机地址。

## 1. 先说结论：框是谁画的

**灰白色圆角描边框不是百度 CarLife 画的，也不是手机投屏画面的一部分，是车机 HMI 自己画的。**

证据来自把只读探针注入运行中的 HMI 后遍历 widget 树（CarLife 正在显示时）：

```text
CARLIFE_MAIN     | de.vw.mib.widgets.View       bounds=0,0,1365,700     vis=true
Canvas_Container | de.vw.mib.widgets.Container  bounds=0,0,1365,700
Canvas           | de.vw.mib.widgets.Canvas     bounds=2,28,1354,666     vis=true
  get_borderImage        = ScaleImage[imageId=1772, insets=40,40,40,40]
  get_borderImageColor   = 0xff,0xff,0xff,0xff
  get_borderImageMode    = 0
  get_borderImagePadding = -12,-12,-12,-12
```

车机在 CarLife 视频层之上盖了一个 `Canvas` 控件，一一张 40px inset 的九宫格描边图（imageId 1772），颜色纯白，`borderImageMode = 0` 表示"绘制描边"。设成 `-1` 即完全不绘制。

这些方向**已经实测排除，不要再走**：CarLife 的 `application.json`（只有一个 `{}`）、全机 QML（数量为 0）、`adaptation.swap`/`carfunction.swap`/`coding.swap`（canvas/border/carlife 命中 0）、`Scenes/car.res` 与 `images.mcf`（私有格式）、改投屏分辨率（框的位置粗细完全不变）。

## 2. 方案原理

三段：

1. **必须常驻。** `Canvas` 跟随 App-Connect desktop 一起创建，断开投屏整个销毁，重连就是新对象。改一次不够，必须盯着。
2. **靠轮询，不靠事件。** 这台车机上拿不到可靠的"手机来了"信号：USB 设备数只对有线有效；DHCP 租约文件（`/data/lge/wlan/dhcpd.leases`）在断开重连时 md5 与 mtime 完全不变（实测 `d02552f12d50d6328ce71b6a2f2a3382` 前后一致），因为 dhcpd 认为租约仍在有效期。于是 agent 在 UI 线程上**每 100ms 遍历一次 widget 树**，发现 `Canvas` 且 `borderImageMode != -1` 就改。
3. **用 Attach，不改 jar。** HMI 是标准 JVM，自一 `tools.jar`，通过 `VirtualMachine.attach(pid)` 把 agent 注入运行中的进程。agent 全程纯反射，不引用任何 `de.vw.mib` 类，**不修改任何文件**，重启即消失。

性能：反射方法按 `类名#方法名/参数个数` 缓存后，热态单次全树扫描约 **0.8–1.3ms**，占 UI 线程约 **1%**；刚开机 JIT 未热时约 **2.3ms**。界面切换瞬间单次可冲到 14–23ms，可能产生一帧抖动，日常不可感知。

**绝对不要**改字节码 + 前置 bootclasspath + `systemctl restart vw-hmi.service`。实测会导致车机连续重启两次、失联十几分钟。本方案故意避开这条路。

## 3. 诊断（装之前必做）

只读，不改任何东西，扫一次树写一个文本文件。

```sh
cd vw-id-carlife-white-border-fix
CAR_HOST="$CAR_HOST" ./scripts/probe.sh
```

脚本会自己找 HMI pid、上传只读探针、注入、并把结果抓回本地 `./probe.txt`。

**判定标准**：输出里必须有

```text
== Canvas | de.vw.mib.widgets.Canvas
   ...
   get_borderImageMode = 0 [Integer]
```

有 → 适用，继续第 4 节。
只有 `CARLIFE_MAIN` 没有 `Canvas`，或没有 `get_borderImageMode` → **这台车的 HMI 结构不同，停止，不要硬装。**

> 诊断时让 CarLife 或 CarPlay 保持在显示状态。首页状态下 widget 树里不会有 App-Connect 的节点，扫出来 `hits=0` 是正常的，不代表不适用。

## 4. 安装

```sh
CAR_HOST="$CAR_HOST" ./scripts/install.sh
```

脚本会：

- 在车机上创建 `$REMOTE_DIR`
- 上传 `border-fix.jar`、`attach-loader.jar`、`boot.sh`（用 `ssh cat >` 流式上传，避免新版 scp 默认走 SFTP 引起的 `Connection closed`）
- **若 HMI 正在运行，立即注入一次**，不需要等重启
- 打印 `agent.log` 最后几行

装完直接去看 CarLife（可能需要退出投屏再进一次），框应该已经消失。

脚本**不会**重启车机，也**不会**执行 `systemctl restart vw-hmi`。

## 5. 开机自启

```sh
CAR_HOST="$CAR_HOST" HOOK=/data/lge/wlan/hook.sh ./scripts/install_hook.sh
```

**`HOOK` 必须由车主指定**，因为每个 root 方案挂钩的文件都不一样。本方案作者这台是 `/data/lge/wlan/hook.sh`，你的可能是 `/vw/hmiroot.sh`、`/etc/init.d/` 下某个脚本，或其他位置。不指定时脚本会在几个常见路径里探测，但探测失败就只打印手动步骤，不会乱写。

脚本做三件事：

1. 检查目标文件里是否已有标记块（`# >>> carlife-border-fix >>>`），有就退出，不重复插。标记名是项目旧名，**故意保留不改**——车机上已经写进去了，改名字会导致脚本认不出、重复插入
2. 用标记块插入 `[ -f "$REMOTE_DIR/boot.sh" ] && /bin/sh "$REMOTE_DIR/boot.sh" &`
3. `sh -n` 语法校验，不通过立刻回滚

三个硬性要求：

- **末尾的 `&` 不能省**，我们只是搭车，不能阻塞车机开机流程。
- 位置放在 sshd / adb 那几行**之后**。
- 如果 hook 脚本本身是被 `&` 放到后台执行的，我们这行同样一 `&`，不冲突。

`boot.sh` 在开机时的行为：

1. 检查 `/tmp/borderfix.done`，本次开机已成功过就直接退出
2. 轮询等 HMI 的 java 进程出现（最多约 3 分钟，2 秒一次）
3. `sleep 6`，让 JVM 站稳
4. 调 Attach 注入，最多 18 次，间隔 5 秒
5. 在 `agent.log` 里看到 `watching` 就写成功标记

**为什么是 6 秒，而不是更久**：agent 注入后如果 dispatcher 还不可用，它不会退出，而是在自己的循环里每 200ms 重试一次，一旦就绪立刻开始扫描。所以早注入没有代价。

这里有个坑值得单独记住。`ServiceManager.eventDispatcher` 这个静态字段会先被填上一个占位对象，之后才换成真正的 dispatcher，两个时刻都在开机第 8～9 秒前后，几乎重合。只判 `null` 的写法会锁在那个占位对象上，此后每一轮都找不到 `invoke(Runnable)`，agent 表面在跑、实际一掌不落。现在的版本要求目标对象的类上确实存在一个能接受 `Runnable` 的 `invoke` 方法，不满足就当"还没就绪"继续等。

v8 时代这里写的是 `sleep 45`，因为那时的 agent 拿不到 dispatcher 就直接 `return`、不常驻，必须等 HMI 完全起来，代价是冷启动后前 47 秒框一直亮着。现在的做法把这个等待从"开机脚本死等"改成了"agent 自己等"：实测开机第 7 秒注入、第 15 秒 dispatcher 就绪，而 HMI 界面那会儿还没画完，车主根本来不及点开 CarLife。

## 6. 验证

重启后：

```sh
CAR_HOST="$CAR_HOST" ./scripts/verify.sh
```

通过时看到：

```text
boot.log : installed ok (try 0)
agent.log: installed ... watching ...
RESULT: PASS
```

`agent.log` 里出现 `set mode 0 -> -1` 和 `patched canvas=1 changed=1`，说明已经实际改过一次，这是最硬的证据。

一次完整的冷启动实测（ID.3 / 2976）：

```text
10:43:40  boot start
10:43:42  hmi pid 2919
10:43:47  installed loader=bootstrap
10:43:55  dispatcher ready after 8224ms
10:45:02  set mode 0 -> -1 changed=1
```

开机第 15 秒 agent 就位，CarLife 出现后 100ms 内描边关闭。

再看长期心跳：

```sh
ssh "$CAR_HOST" "tail -5 $REMOTE_DIR/agent.log"
```

形如 `alive scans=N canvas=0 avgCost=...us scan=100ms`。`canvas=0` 表示当前没找到 Canvas（CarLife 没开），正常。

## 7. 失败时

先读 `references/troubleshooting.md`。高频判断：

- `boot.log` 是 `no hmi pid after 90x2s`：HMI 进程名不是 `de.vw.mib.installation`，或开机太慢超过 3 分钟。手动跑 `ps -eo pid,args | grep -i mib` 看实际进程名。
- `boot.log` 是 `attach failed after 18 tries`：Attach 本身没成功。先手动跑一次 `AttachLoader` 看 `ERROR:`，常见是 pid 找错或 `tools.jar` 路径不对。"注入太早"不再是失败原因——agent 会自己等 dispatcher。
- Attach 报 `Agent JAR loaded but agent failed to initialize`，且 `agent.log` 一个字节都没写：先去 `references/troubleshooting.md` 对照那三种成因。最常见的是**同一个 jar 路径被第二次 attach**，类加载器用的是缓存里的旧句柄，读不到你刚覆盖进去的新类。
- 装完完全没反应、`agent.log` 不存在：立即注入那一步失败。手动执行 `install.sh` 里那条 `java -cp ... AttachLoader` 命令，看 `ERROR:` 输出。
- 框还在，但一闪就没：agent 工作正常，只是 100ms 窗口。可把 `scan.ms` 调到 50。
- 框完全不变，`agent.log` 里 `scans` 在涨但 `canvas` 一直 0：CarLife 没在显示，或这台车 HMI 结构不同，回第 3 节诊断。
- 框位置或宽度不对：本方案只关描边，不动 bounds。如果连画面尺寸都不对，那是别的问题，不是本包的职责。

**不可做**：`systemctl restart vw-hmi`、改 jar 字节码、`pkill -f <脚本名>`（会匹配到执行该命令的 shell 自身，打断自己的 SSH）。

## 8. 回滚

```sh
CAR_HOST="$CAR_HOST" HOOK=/data/lge/wlan/hook.sh ./scripts/uninstall.sh
```

脚本会移除 hook 里的标记块、删除 `$REMOTE_DIR`、清掉 `/tmp/borderfix.done`。

然后手动重启车机。**注意：Java agent 一旦注入就无法从运行中的 JVM 卸载**，所以在重启前，框仍然是被改掉的状态，这是正常的，不是回滚失败。

最少回滚动作（脚本不可用时）：

```sh
ssh "$CAR_HOST" 'rm -rf /lge/app_rw/borderfix /tmp/borderfix.done'
# 再从 hook 里删掉那两行标记
```

重启后彻底回到原厂行为。

## 9. 兼容性与分享边界

- **只在 ID.3 / 2976 / H48.6728.13 上实车验证过。** 2978、2995、3001 均未验证。反射依赖 `de.vw.mib.widgets.Canvas` 与 `set_borderImageMode` 这两个名字，VW 改了就会失效——失效的表现是框还在，不会损坏任何东西。
- 本包**不含**任何原厂固件、jar、地图数据，也**不含** SSH 密码、私钥或车机地址。车主用自己的凭证操作自己的车。
- `assets/agent/attach-loader.jar` 是一个很薄的 JDK Attach 命令行包装，来自社区公开的 CarPlay 全屏方案（`vw-carplay-fullscreen`），已实车验证可用。`assets/agent/src/AttachLoader.java` 是功能等价的自写实现，**尚未实车验证**，可自行编译替换。
- `assets/agent/src/` 下是 `border-fix.jar` 与 `probe-readonly.jar` 的完整源码（纯反射，无 `de.vw.mib` 依赖），便于审计和二次开发。编译用 JDK 8，`-source 8 -target 8`。
- 换版本时**包名和 jar 文件名都要换**。JVM 会复用已加载的旧类；更隐蔽的是同一个 jar 路径第二次 attach 时，类加载器沿用缓存里的旧句柄，你把新 jar 覆盖上去它照样读不到，表现为"类连静态初始化都不执行、也不留任何日志"。实测踩过一次，换文件名立刻恢复。
- 注入失败是静默重试，最坏情况就是框照旧，不会让车机变砖。

## 10. 参考

- `references/technical-notes.md`：HMI 架构、widget 树结构、Canvas 参数全表、Attach 机制、开机时序、性能实测。
- `references/troubleshooting.md`：按症状排查，含已证明无效的方案清单。
- `references/validation-record.md`：本方案在实车上的完整前后数据与各版本迭代表。
- `scripts/probe.sh`：只读诊断探针。
- `scripts/verify.sh`：安装后一致性检查。
- `scripts/install_hook.sh` / `remove_hook.sh`：开机自启的插入与移除。