# 排障

按症状查。每条都是实车踩过的，不是推测。

---

## 快速自检顺序

装完不对劲，按这个顺序走，不要跳步：

1. `cat /lge/app_rw/borderfix/boot.log` —— 开机那一步成没成
2. `tail -30 /lge/app_rw/borderfix/agent.log` —— agent 活没活、改没改
3. `ps -eo pid,args | grep -i mib` —— HMI 进程在不在，名字对不对
4. 去 CarLife 界面看一眼 —— 框在不在

---

## 症状：`boot.log` 里是 `no hmi pid after 90x2s`

**含义**：等了 3 分钟没找到 HMI 进程。

**可能原因**

- 进程命令行里没有 `de.vw.mib.installation` 这个串。不同 HMI 构建的启动方式可能有差异。
- 车机开机特别慢，超过 3 分钟。

**处理**

```sh
ps -eo pid,args | grep -i mib
```

看实际命令行，把 `boot.sh` 里的 `HMI_MARK=de.vw.mib.installation` 改成实际存在的锚点。改完重新 `install.sh` 上传。

如果确实只是慢，把 `while [ "$i" -lt 90 ]` 的 90 调大（每轮 2 秒）。

---

## 症状：`boot.log` 里是 `attach failed after 12 tries`

**含义**：attach 调用了，但 `agent.log` 里始终没出现 `watching`。

**先看 `agent.log` 有没有内容**

```sh
cat /lge/app_rw/borderfix/agent.log
```

**情况 A：完全空文件**

说明 `loadAgent` 没成功，或者 agent 一进去就抛异常在写日志之前。手动跑一次：

```sh
PID=$(ps -eo pid,args | grep de.vw.mib.installation | grep -v grep | awk '{print $1}' | head -1)
/lge/hmi/jvm/bin/java -cp /lge/hmi/jvm/lib/tools.jar:/lge/app_rw/borderfix/attach-loader.jar \
  carplay.loader.AttachLoader --pid $PID \
  --agent /lge/app_rw/borderfix/border-fix.jar \
  --options "log=/lge/app_rw/borderfix/agent.log"
```

看它打印的 `ERROR:`。常见：

- `agent jar not found` —— 路径错，或文件没传上去
- `AttachNotSupportedException` —— 目标 JVM 没开 Attach，或 pid 不对
- `AgentLoadException` —— jar 的 `Agent-Class` 与文件不匹配

**情况 B：有 `error=`**

- `error=no_hmi_classloader` —— 见 `technical-notes.md` 第 1 节。注意：`loader=bootstrap` 是**正常**的，`null` 类加载器是合法状态。如果你看到的是这个错误，说明代码把 `null` 当失败了，那是旧版本，用包里的新 jar。
- `error=no_eventdispatcher` —— 两个候选 `ServiceManager` 类名都没命中。日志里会列出所有以 `ServiceManager` 结尾的类名（`candidate=...`），据此改代码。
- `error=no_screen` —— 拿不到 `DesktopManager.getScreen()`。通常是注入太早，widget 系统还没起来。

**情况 C：有 `installed` 但没有 `watching`**

看有没有 `watching` 之外的行，比如 `scan error`。也可能日志缓冲问题——等一下再看。

**情况 D：一直 `watching` 正常，但 `canvas` 一直是 0**

这是**最常见、最容易被误判为失败**的情况。它只说明当前没有 App-Connect 视图：

```text
alive scans=100 canvas=0 lastCost=1025us
```

首页状态下这是**正确**的。去开一次 CarLife，应该看到：

```text
set mode 0 -> -1 canvas=1 changed=1
```

---

## 症状：装完当场没反应，`agent.log` 不存在

`install.sh` 的立即注入那一步失败了。脚本用的是 `|| true`，不会中断，所以看起来"装完了"。

手动执行上面那条 `AttachLoader` 命令，看真实报错。

另一个常见原因：`install.sh` 里找 pid 用的是 `ps | grep de.vw.mib.installation`，如果车机 `ps` 不支持 `-eo pid,args`（busybox 差异），会拿不到 pid。试 `ps aux` 或 `ps -ef`。

再一个：**用 `-eo pid,args` 时行首有空格，`cut -d" " -f1` 会取到空串**，于是 `--pid` 把后面的 `--agent` 当成自己的值，`AttachLoader` 报 `unknown argument: /path/to/border-fix.jar`。用 `sed 's/^ *//'` 先去掉行首空格，或用 `awk '{print $1}'`。

### 分支：报 `Agent JAR loaded but agent failed to initialize`，且日志一个字节都没有

这个错误说明类加载阶段就失败了，不是逻辑问题。按顺序排除：

1. **同一个 jar 路径被第二次 attach。** 类加载器会沿用缓存里的旧 jar 句柄，你覆盖进去的新内容它看不到。换一个新文件名（`border-fix-v12.jar` 之类）重新试，一次就能分辨。**这是历史踩过次数最多的一个。**
2. **换版本没换包名。** 旧类已在 JVM 里，`probe10.BorderFix` 再加载会用旧的。
3. jar 打坏了。本地 `javac -cp xx.jar <包名>.<类名>` 跑一下，能加载就是好的。

最快的判别办法：在类里加一个静态初始化块，往固定路径写一个 marker 文件。

- marker 没出现 → 类根本没被初始化，属于加载层（第 1、2 条）。
- marker 出现但 `agentmain` 没日志 → 逻辑层问题，在 `agentmain` 外面套 `try/catch`，把栈打到文件里。

---

## 症状：框还在，但一闪就没了

agent 工作正常，只是**采样窗口**的问题。

100ms 周期意味着最坏情况框会显示约 0.1 秒。如果肉眼能看到，说明周期偏大或者有别的延迟。

**先确认实际周期**：

```sh
cat /lge/app_rw/borderfix/scan.ms 2>/dev/null || echo "default 100ms"
```

如果之前测试时写过 `scan.ms` 忘了删，会被一直读到。删掉：

```sh
rm -f /lge/app_rw/borderfix/scan.ms
```

还想更快，写 50：

```sh
echo 50 > /lge/app_rw/borderfix/scan.ms
```

**注意**：这个方案物理上做不到 0 帧。要 0 帧只能改 `Canvas` 的默认值（改字节码），而那条路会把车机搞成循环重启，不要走。

---

## 症状：`agent.log` 被 `no_dispatcher_invoke` 或 `IllegalAccessException` 刷屏

两种都说明在跑旧版 agent：

- 每 100ms 一条 `error=no_dispatcher_invoke`：锁在了开机早期的假 dispatcher 上，扫描一次都没跑过。v9 的缺陷。
- 每 100ms 一条 `scan_error=java.lang.IllegalAccessException ... de.vw.mib.event.internal.dispatcher.k with modifiers "public"`：真 dispatcher 找到了，但没做 `setAccessible`，跨包调不动包私有类。v10 的缺陷。

包内当前的 agent 两个都修了。直接用 `scripts/install.sh` 覆盖安装，然后重启车机（旧 agent 无法从运行中的 JVM 卸载）。

---

## 症状：框完全不变，`scans` 在涨但 `canvas` 一直是 0

三个可能，按概率排：

**1. CarLife 没在显示**

先开 CarLife 再看。首页 `canvas=0` 是正常的。

**2. 这台车的 HMI 结构不同**

跑 `scripts/probe.sh`，看 dump 里有没有 `de.vw.mib.widgets.Canvas`。没有就是结构不同，本包不适用，**停止**。

**3. 注入的是旧版本 jar**

JVM 会复用已加载的类。如果这次开机中途换过 jar，新的不会被加载。重启车机，让 `boot.sh` 重新注入。

---

## 症状：框位置或宽度不对

本方案**只关闭描边绘制**，不改变 `Canvas` 的 bounds，也不改画面尺寸。

如果画面本身尺寸不对（黑边、拉伸、触摸偏移），那是另一个问题——投屏协商分辨率的问题，属于 `viewhandler.jar` 那一层，不是本包的职责。不要试图用本项目去修。

---

## 症状：某个 widget 消失/画面变空白

`borderImageMode = -1` 只影响描边绘制，理论上不会让内容消失。

如果真出现，**立刻回滚并重启**：

```sh
CAR_HOST=... ./scripts/uninstall.sh
```

然后重启车机。重启后 agent 不在了，一定恢复原样。

如果重启后仍异常，说明问题不在本包（因为 agent 是纯内存的，重启即消失），往别处查。

---

## 症状：车机变卡、界面掉帧

看 `agent.log` 里的耗时：

```sh
grep -E 'lastCost|avgCost' /lge/app_rw/borderfix/agent.log | tail -5
```

正常值 `1000–1700us`。如果持续高于 `5000us`：

1. 把 `scan.ms` 调到 200 或 300
2. 如果还高，说明这台车的 widget 树比 2976 大得多，考虑卸载

注意：切换界面的瞬间单次冲到 14–23ms 是**正常**的，那是遍历整棵树的一次性成本。

---

## 症状：开机自启没生效，但手动跑 boot.sh 能成

**1. hook 里那行没被调用**

- 确认插入位置在真正会执行的函数里（不是函数外面、不是 `exit` 之后）
- 在 hook 里临时加一句 `echo test >> /tmp/hook-ran.log`，重启看有没有写

**2. 少了末尾的 `&`**

去掉 `&` 会让 `boot.sh` 同步执行，阻塞开机。表现是整个开机流程卡住几十秒甚至更久。

**3. `/tmp/borderfix.done` 残留**

如果车机不是真重启（比如只是休眠唤醒），`/tmp` 没清空，`boot.sh` 会直接退出。手动删掉：

```sh
rm -f /tmp/borderfix.done
```

**4. hook 被别的程序覆盖**

有些 root 方案的 hook 会被开机流程重新生成。这种情况要把注入做在生成之后，或者换一个更稳定的挂载点。

---

## 症状：`scan.ms` 写了没生效

agent 主循环每轮比对文件 **mtime**。如果写入太快、mtime 分辨率不够（某些文件系统 1 秒粒度），可能同一秒内改两次检测不到。

等一秒再写，或者写两次。

---

## 已证伪的方案（不要再试）

这些全部实车验证过，无一可行。列出来是为了省下别人的时间。

| 方向 | 结果 |
|---|---|
| 改 CarLife 的 `application.json` | 文件内容只有 `{}`，没有任何界面配置 |
| 改 `adaptation.swap` / `carfunction.swap` / `coding.swap` | 搜 canvas / border / carlife，命中 0 |
| 解包 `Scenes/car.res` / `images.mcf` | 私有格式，无公开工具 |
| 全机找 QML 文件 | 数量 0，这代 HMI 不是 QML |
| 反编译 `carlife` 二进制（559 KB） | 无界面文字、无 png/mcf 引用，说明它不管绘制 |
| 改投屏分辨率 / 画面比例 | 框的位置和粗细完全不变 |
| 用 `screenshots` 截屏取证 | 需要插 U 盘，且截不到投屏层 |
| 重刷 2976 固件 | 只有百度网盘源，且不可降级 |
| 改 `CanvasUI` 字节码 + bootclasspath 前置 + 重启 HMI | **车机连续重启两次，失联十几分钟**，靠 SSH 重试救回 |
| 用 DHCP 租约文件当"手机来了"信号 | 断开重连时文件 md5/mtime 完全不变 |
| 用 USB 设备数当信号 | 只对有线条有效 |

---

## 绝对不要做的事

1. **`systemctl restart vw-hmi`**（或 `vw-hmi.service` 的任何 restart）。这是把车机搞成循环重启的最快方式。重启车机请用整车重启或休眠唤醒。
2. **改 `/vw/hmi/jar/` 下的任何 jar**。那是 54 MB 的主 jar，动一个字节都可能破坏签名校验或类加载。
3. **`pkill -f <脚本名>`**。会匹配到执行这条命令的 shell 自身，直接打断自己的 SSH 会话。要杀进程用准确 pid。
4. **在同一个 HMI 进程里反复注入同名 Agent**。JVM 复用旧类，你会得到"改了没效果"的假象，然后开始怀疑一切。
5. **把 `Can-Redefine-Classes` 设成 true 然后尝试 retransform**。本方案不需要，开了只会诱导后来者去改字节码。

---

## 收集信息（反馈问题时附上）

```sh
cat /lge/app_rw/borderfix/boot.log
tail -40 /lge/app_rw/borderfix/agent.log
ps -eo pid,args | grep -i mib | head -3
ls -l /lge/app_rw/borderfix/
cat /lge/app_rw/borderfix/scan.ms 2>/dev/null
```

外加：车型、车机软件版本（设置里能看到）、HMI 构建号（`ls /vw/hmi/jar/`）。