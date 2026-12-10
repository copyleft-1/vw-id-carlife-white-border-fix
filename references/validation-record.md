# 实车验证记录

车：大众 ID.3
车机软件：2976
HMI 构建：`MIBHMI-STD-H48.6728.13`
中控：1365×700
验证日期：2026-12-10

---

## 一、终态

**通过。** 用户最终口头确认，多次、多路径：

> 「连上 CarLife、退出来再进去、返回车机再从系统主页进去，都看不到那个框。」

> 「刚刚又使用了 CarLife 导航了，全程没有见到框线。」

这里的"看不到"是指肉眼不可见，不是"帧级为零"。本方案是 100ms 轮询，物理上存在 0.1 秒窗口。

---

## 二、版本迭代表

| 版本 | 文件 | 大小 | 触发方式 | 周期 | 结果 |
|---|---|---|---|---|---|
| probe4 | `border-fix.jar` | 7,380 B | USB 设备数变化 | 事件 | 有线可用，无线完全不动 |
| probe5 | `border-fix5.jar` | 7,184 B | 定时全树轮询 | 2 s | 有效，但重连时框会停留约 0.5 s |
| probe6 | `border-fix6.jar` | 8,070 B | DHCP 租约 + USB | 300 ms 窗口 | **信号源失败**，从未触发 |
| probe7 | `border-fix7.jar` | 7,795 B | 定时全树轮询 + 方法缓存 | 300 ms | 单次扫描降到 1.025 ms |
| probe8 | `border-fix8.jar` | 8,602 B | 同上，周期下调 | **100 ms** | 日常可用，但冷启动有约 47 秒空窗 |
| probe9 | `border-fix.jar` | 8,888 B | 早注入 + 循环内等 dispatcher | 100 ms | **失败**：锁在假 dispatcher 上，一次扫描都没跑 |
| probe10 | `border-fix10.jar` | 9,357 B | probe9 + dispatcher 类型校验 | 100 ms | 走到真 dispatcher，但缺 `setAccessible`，每轮 `IllegalAccessException` |
| probe11 | `border-fix.jar` | 9,371 B | probe10 + `setAccessible` + Method 缓存 | **100 ms** | **定稿**：冷启动开机第 15 秒就绪，实车看不见框 |

### probe4：只对有线条有效

日志证据（`agent.log`）：

```text
03:54:55  usb 6->9
03:55:11  usb 9->8
03:55:13  set mode 0 -> -1, canvas=1 changed=1
```

有线插入时确实改了。但用户改用无线连 CarLife 后，"完全没有反应"——因为无线连接不改变 USB 设备数（空载基线 6）。

**教训**：把"有线插入"当成"投屏开始"，是错误假设。

### probe5：改成定时轮询，脱离 USB 依赖

日志：

```text
04:14:59  set mode 0 -> -1
04:14:59  patched canvas=1 changed=1
```

用户当场确认"框没有了"（无线连接下）。但随后报告：

> 「退出再进会有框停留约 0.5 秒，不是每次都有。」

这是 2 秒采样窗口的必然结果：新 Canvas 建出来后，最坏要等 2 秒才被改。0.5 秒的观感符合随机采样的分布。

### probe6：试图做"事件驱动"，失败

思路：用 DHCP 租约文件内容哈希当"手机连上了"的信号，检测到变化就进入 10 分钟 / 300ms 的高速窗口。

实测：

- 用户断开 WiFi 再连上
- `/data/lge/wlan/dhcpd.leases` 的 md5 仍是 `d02552f12d50d6328ce71b6a2f2a3382`
- mtime 仍是 04:32:18，全程没有变化
- 日志里从未出现 `arming`

原因：dhcpd 认为原租约仍在有效期，直接续用，不重写文件。

**这条路彻底作废。** 详细分析见 `technical-notes.md` 第 3 节。

### probe7：性能突破

把反射 `Method` 按 `类名#方法名/参数个数` 缓存后（用 `MISSING` 哨兵标记确实不存在的方法，避免重复查找），单次全树扫描从估计 10 ms 降到实测：

```text
alive scans=100 canvas=0 lastCost=1025us
```

1.025 ms。这才让缩短周期变得可行。

### probe8：定稿

在 probe7 基础上把周期从 300 ms 降到 100 ms，并支持运行时调参文件 `scan.ms`。

实测耗时：

```text
avgCost=1262us
avgCost=1622us
```

按 100 ms 周期、1.3 ms 计算，UI 线程占用约 1.3%。

---

## 三、开机自启验证

### 第一次（boot.sh → border-fix.jar，probe4）

```text
=== boot start 2026-12-10T04:09:05Z ===
hmi pid=2904 after 0x2s
installed ok (try 0)
```

- 开机时间：04:09:04
- HMI 进程出现：04:09:06
- sleep 45 结束：04:09:51
- 注入成功：04:09:51

全程 46 秒（45 + 1）。同一时刻确认灯光精灵（另一个独立项目）也是 active。

### 第二次（boot.sh → border-fix5.jar，probe5）

```text
=== boot start 2026-12-10T04:32:13Z ===
hmi pid=2926 after 0x2s
installed ok (try 0) agent=border-fix5.jar
```

开机 04:32:12，同样第一轮就命中。

### boot.sh 修掉的一个真 bug

早期判据是：

```sh
tail -n 40 "$AGENT_LOG" | grep -q 'watching'
```

问题：`agent.log` 跨开机保留。上一次开机留下的 `watching` 行会让本次误判成功——哪怕这次注入其实失败了。

现在改为：

1. 开机先把 `agent.log` 归档成 `agent.log.1`
2. 清空 `agent.log`
3. `BASE=$(wc -l < "$AGENT_LOG")` 记录起始行号（清空后为 0）
4. 只看 `tail -n +$((BASE + 1))`，即本次新增行

---

## 四、用户观感记录（按时间顺序）

这些是判断"够不够用"的直接依据。

1. probe4（USB 触发，有线）：「一闪就消失，不到 0.5 秒」
2. probe5（2 秒轮询，无线）：「框没有了」→ 随后：「退出再进会有框停留约 0.5 秒，不是每次都有」
3. probe8 初测：「我刚才操作过了…看不到那个框。也许是太快了，我反正我看不到」
4. probe8 复测（导航全程）：「全程没有见到框线，就看看下次冷启动时的情况吧」
5. 最终：「连上 CarLife、退出来再进去、返回车机再从系统主页进去，都看不到那个框」

第 3 条里的"也许是太快了"值得注意：用户自己也不确定是不是真的没有，还是快到看不见。第 5 条是在明确知道要看什么之后，走完整流程确认的，可信度最高。

---

## 五、性能峰值与一个被排除的疑点

界面切换瞬间单次扫描耗时峰值：

```text
23222us  18466us  16535us  16432us  15548us  14784us  14675us  14007us
```

14–23 ms，超过一帧（16.7 ms）。

**疑点**：用户反馈"开机后第一次挂倒挡，会看到'正在启动 APP'提示一闪"。

**排除过程**：用户回忆，这个提示在改灯光精灵那天（border-fix 还没装）就已经见过。时间线排除法证明与本项目无关，属车机应用冷启动固有行为。

**结论**：不处理。

---

## 六、本轮验证的局限（必须如实说明）

1. **多版本叠加运行。** 当前这次 HMI 会话里同时存在 probe4、probe5、probe6、probe7、probe8 五个 agent（Java agent 注入后无法卸载）。所以"看不见框"是所有版本共同作用的结果，**偏乐观**。

2. **probe8 单独运行的冷启动表现尚未验证。** 重启后 `boot.sh` 只会拉起 probe8，那时才是干净的单版本环境。下次冷启动需要重新确认一遍。

3. **只在一台车、一个版本上验证。** 2978 / 2995 / 3001 全部未验证。

4. **"看不见"是主观判断。** 没有做高速摄像或帧级取证。理论上 100ms 窗口内仍有极小概率被捕捉到。

---

## 七、下次冷启动要确认的事

1. `boot.log` 里 `installed ok (try 0)`
2. `agent.log` 里只有一组 `installed`，没有多个版本的记录
3. 有线连、无线连、退出重进、返回主页再进，四种路径各看一次
4. 行车中导航转弯、界面无明显掉帧
5. 倒车影像切换正常

---

## 八、已知的边界

- `Canvas` 描边是黑的/灰的？本方案只关"是否绘制"，不改颜色。如果 VW 哪天换成默认不画但用别的方式画框，本方案失效。
- `borderImage` 的 imageId 1772 是这张皮肤里的编号。换皮肤（`skin1` 之外）可能不同，但 `borderImageMode` 这个开关是通用的。
- 反射依赖 `de.vw.mib.widgets.Canvas` 与 `set_borderImageMode` 两个名字。改了就失效，表现是框还在，不会坏别的。

---

## 九、冷启动延迟：从 v9 的失败到 v11 的定稿

### 触发的反馈

> 「我刚才重启了一下车机，然后进 CarLife 导航，进去 CarLife 之后那个框有十几秒才消失，我感觉就是车机启动之后你这个监控程序它运行的有点滞后了。」

### 根源

不是"监控滞后"，是**监控压根还没进内存**。

v8 的链路是：HMI 进程出现 → `sleep 45` → attach。如果车主在这 47 秒内进了 CarLife，框就一直亮着。之所以要死等 45 秒，是因为 v8 的 `agentmain` 在 `eventDispatcher` 为 null 时直接 `return`、不常驻。

### v9 的尝试与失败

思路是把"开机脚本死等"换成"agent 自己等"，`sleep 45` 降到 `sleep 6`。实车冷启动的完整日志：

```text
12-10 10:28:54 v9 installed loader=bootstrap
12-10 10:28:54 v9 watching scan=100ms
12-10 10:29:03 v9 dispatcher ready after 8611ms, since agent start 8611ms
12-10 10:29:03 v9 error=no_dispatcher_invoke
...（每 100ms 一条，一次开机累计 5,572 行）
```

结论很干脆：**v9 从未真正执行过一次扫描，比 v8 还差。**

两个缺陷：

1. `ServiceManager.eventDispatcher` 在第 8.6 秒已经非 null，但那个对象不是真正的 dispatcher，类上没有 `invoke(Runnable)`。只判 null 就锁死了。
2. 真正的 dispatcher 实现类是 `de.vw.mib.event.internal.dispatcher.k`，**类本身包私有**，跨包反射调用需要 `setAccessible(true)`。v8 做过，重写时漏了。因为缺陷 1 让 v9 走不到这一步，缺陷 2 一直没暴露。

### v10 → v11 的修复过程

v10 加上"目标类必须存在能接受 `Runnable` 的 `invoke`"这一校验后，注入即跑通，第二个缺陷当场显形：

```text
v10 dispatcher ready after 0ms
v10 scan_error=java.lang.IllegalAccessException: Class probe10.BorderFix
    can not access a member of class de.vw.mib.event.internal.dispatcher.k with modifiers "public"
```

补上 `setAccessible(true)` 并把 Method 缓存下来，得到 v11。

中途还踩了一个坑：把新 jar 覆盖到旧文件名 `border-fix.jar` 上再次 attach，类加载器沿用缓存里的旧句柄，**连静态初始化都不执行、日志一个字节都没有**，attach 只报 `Agent JAR loaded but agent failed to initialize`。换新文件名立刻恢复。详见 technical-notes 第 5.2 节。

### v11 实车验收（2026-12-10）

运行期手工注入（HMI 已完全就绪）：

```text
10:37:28  v11 installed loader=bootstrap
10:37:28  v11 watching scan=100ms
10:37:28  v11 dispatcher ready after 0ms
10:38:29  v11 alive scans=600 canvas=0 avgCost=1246us scan=100ms
10:41:57  v11 set mode 0 -> -1 ret=null node=de.vw.mib.widgets.Canvas
10:41:57  v11 patched canvas=1 changed=1 cost=6861us
```

冷启动（hook → boot.sh → `border-fix.jar`）：

```text
10:43:40  boot start
10:43:42  hmi pid=2919 after 0x2s
10:43:47  installed loader=bootstrap
10:43:55  dispatcher ready after 8224ms
10:45:01  alive scans=600 canvas=0 avgCost=2276us scan=100ms
10:45:02  set mode 0 -> -1 changed=1 cost=9481us
```

车主观感记录：

> 「没有看到这个框。主界面也正常。」

### 结论

- 开机第 7 秒注入、第 15 秒 dispatcher 就绪，而 HMI 界面那时还不能操作。冷启动后"框亮着"的窗口在实际操作中已经不成立。
- 热态单次扫描 0.8–1.3ms；刚开机 JIT 未热时 2.3ms。
- 从 CarLife 画面出现到描边关闭，≤100ms（一个扫描周期）。

### 遗留

- `sleep 6` 仍是经验值。v11 在这个注入点稳定，但没有更早/更晚的对比数据。
- `watching` 作为 boot.sh 的成功判据，只代表 agent 已常驻内存，不代表已开始扫描（设计如此，无害）。
- 冷启动阶段的 `avgCost` 采样只有一次，长期稳定值应以热态数据为准。

