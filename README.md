# vw-id-carlife-white-border-fix

去掉大众 MEB 车机（ID. 系列）**CarLife 投屏画面外面那圈白色圆角描边**。

不改固件、不刷机、不动只读分区、不重启 HMI。运行时通过 JDK Attach 注入一个纯反射的常驻小程序，把车机自己画的描边关掉，重启车机即恢复原样。

## 先看这里：能不能用在你车上

| 项目 | 情况 |
| --- | --- |
| **已实车验证** | 大众 ID.3 · 车机软件 **2976** · HMI `MIBHMI-STD-H48.6728.13` · 1365×700 中控 |
| **冷启动表现** | 两次独立验证通过：开机 +7 秒注入，+15 秒就位，不存在可见空窗 |
| **未验证** | ID.4 / ID.6 / ID.Buzz，以及 2978、2995、3001 等其他软件版本 |
| **必要前提** | 车机已 root，并且能 SSH 免密登录 |
| **改动范围** | 纯运行时注入，**不写任何文件**、不碰只读分区，进程退出即失效 |
| **最坏情况** | HMI 异常，重启车机即恢复原样。不会变砖 |

**其他版本请先跑只读诊断**，不要直接装。探针只读取，不写任何东西：

```sh
export CAR_HOST=root@<你的车机地址>
./scripts/probe.sh
```

确认输出里 `borderImage` = 1772、`borderImageColor` = `0xffffffff`、`borderImageMode` = 0 这几项对得上，再往下走。对不上说明你这版的描边不是同一个 widget 画的，本方案不适用。

---

## 这框不是百度画的

排查了很久，结论有点反直觉：白框是**车机 HMI 自己画的**。

CarLife 显示时，HMI 的 widget 树里有一个 `de.vw.mib.widgets.Canvas`：

```
Canvas | de.vw.mib.widgets.Canvas | bounds=2,28,1354,666
  get_borderImage        = ScaleImage[imageId=1772, insets=40,40,40,40]
  get_borderImageColor   = 0xff,0xff,0xff,0xff
  get_borderImageMode    = 0
  get_borderImagePadding = -12,-12,-12,-12
```

一张 40px 的九宫格描边图，纯白，`borderImageMode = 0` 表示"画"。设成 `-1` 就完全不画了。这就是全部。

---

## 为什么需要常驻

这个 `Canvas` 跟着 App-Connect desktop 一起创建，**断开投屏就整个销毁，重连就是新对象**。改一次不够，得一直盯着。

试过用"手机连上了"的事件来触发，走不通：

- USB 设备数变化 → 只对有线连有效，无线完全不触发
- DHCP 租约文件（`/data/lge/wlan/dhcpd.leases`）→ 断开重连时 md5 和 mtime 完全不变，dhcpd 认为租约还在有效期

所以只能轮询。最终方案是 **100ms 扫一次 widget 树**，反射方法缓存之后单次约 1–1.3ms，占 UI 线程 1% 左右。

开机自启不靠"等 HMI 完全起来"，而是第 7 秒就把小程序注入进去，让它自己在里面等 dispatcher。实测开机第 15 秒就位，比 HMI 界面能操作还早——所以冷启动后你根本来不及看见框。

---

## 为什么不改 jar

试过改 `CanvasUI` 字节码 + 前置 bootclasspath + `systemctl restart vw-hmi.service`：

**车机连续重启两次，失联十几分钟。**

最后靠"每 2 秒重试 SSH、一连上就还原启动脚本"才救回来。这条路本仓库不会再走。

Attach 是运行时注入，不动任何文件，最坏情况就是没生效，重启即消失。

---

## 怎么用

这个包是一个 Agent Skill：`SKILL.md` 是给 AI 助手读的执行说明，`scripts/` 是配套脚本，`references/` 是技术细节。

丢给你自己的 AI 助手，让它按 `SKILL.md` 走；或者自己照着做：

```sh
export CAR_HOST=root@<你的车机IP>
export REMOTE_DIR=/lge/app_rw/borderfix

./scripts/probe.sh                  # 只读诊断，必须先跑
./scripts/install.sh                # 安装并立即注入
./scripts/install_hook.sh           # 开机自启（HOOK 必须自己指定）
./scripts/verify.sh                 # 验证
```

前置条件：车机已 root，SSH 可用，存在 `/lge/hmi/jvm/bin/java` 与 `/lge/hmi/jvm/lib/tools.jar`。

回滚：

```sh
./scripts/uninstall.sh
```

Java agent 无法从运行中的 JVM 卸载，所以回滚后要重启车机才彻底干净。

---

## 目录

```
SKILL.md                    给 AI 读的执行说明（主入口）
boot.sh                     开机自启脚本
assets/agent/               border-fix.jar / attach-loader.jar / probe-readonly.jar + 源码
references/technical-notes.md    HMI 架构、widget 树、Attach 机制、性能实测
references/troubleshooting.md    按症状排查，含已证伪方案清单
references/validation-record.md  实车数据与版本迭代记录
scripts/                    诊断 / 安装 / 钩子 / 验证 / 卸载
```

---

## 风险

- 只在**一台车**上验证过。反射依赖 `de.vw.mib.widgets.Canvas` 和 `set_borderImageMode` 这两个名字，VW 改了就会失效——失效表现是框还在，不会损坏别的。
- 本包不含任何原厂固件、jar、地图数据，也不含 SSH 密码、私钥或车机地址。
- 任何对车机内部进程的操作都有风险，请自行评估。请确保你能接受"最坏情况下需要重新 root"的后果。

---

## 致谢

- JDK Attach 注入机制参考了社区公开的 CarPlay 全屏方案（`vw-carplay-fullscreen`）
- `attach-loader.jar` 来自该方案，是一个很薄的 `VirtualMachine.attach` 命令行包装，已实车验证可用

## License

MIT