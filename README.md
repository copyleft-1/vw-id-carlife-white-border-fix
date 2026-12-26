# vw-id-carlife-white-border-fix

去掉大众 MEB 车机（ID. 系列）**CarLife 投屏画面外围的灰白色圆角描边框**，让投屏画面像 CarPlay 一样干净。

## 效果对比

| 修复前（灰白色圆角描边框） | 修复后（无框） |
| --- | --- |
| ![修复前](docs/screenshots/borderfix-before.png) | ![修复后](docs/screenshots/borderfix-after.png) |

## 两种方案，任选其一

> 两种方案**不要同时启用**。

| 方案 | 做法 | 特点 |
| --- | --- | --- |
| **方案一（默认）：运行时内存修改** | JDK Attach 注入 `border-fix.jar`，常驻把 `Canvas.borderImageMode` 置为 `-1` | 不改任何文件，重启即恢复，版本兼容性较好；已实车验证 |
| **方案二（可选）：资源替换** | 修改 `viewhandler.jar` 中 `Cm_429C__0.class` 的 `borderImageMode` 字节码 | 不依赖常驻扫描，但强依赖固件版本；仅台架验证，需自行备份并承担风险 |

方案二详情见 [references/resource-patch.md](references/resource-patch.md)。

> **注意**：两种方案都需要 root 权限，并应由使用者**自行在自己的车上操作**。操作前请备份并确认车型/软件版本匹配，风险自负，详见 [DISCLAIMER.md](DISCLAIMER.md)。

## 适用范围

| 项目 | 情况 |
| --- | --- |
| **已实车验证** | 大众 ID.3 · 车机软件 **2976** · HMI `MIBHMI-STD-H48.6728.13` · 1365×700 中控 |
| **冷启动表现** | 两次独立验证通过：开机 +7 秒注入，+15 秒就位，无明显可见空窗 |
| **未验证** | ID.4 / ID.6，以及 2978、2995、3001 等其他软件版本 |
| **必要前提** | 车机已 root，且 SSH 免密登录可用 |
| **改动范围（方案一）** | 纯运行时注入，不写只读分区，不重启 HMI；重启车机即恢复 |
| **最坏情况** | HMI 异常，重启车机即可恢复，不会变砖 |

**其他版本请先跑只读诊断**，不要直接安装。探针只读取，不写任何东西：

```sh
export CAR_HOST=root@<你的车机地址>
./scripts/probe.sh
```

跑诊断时请保持 CarLife / CarPlay 在显示状态。确认输出中：

- `borderImage` = `1772`
- `borderImageColor` = `0xffffffff`
- `borderImageMode` = `0`

对不上说明该版本的描边不是同一个 widget 画的，本方案不适用。

## 快速开始（方案一）

前置条件：车机已 root、SSH 可用，车机上存在 `/lge/hmi/jvm/bin/java` 与 `/lge/hmi/jvm/lib/tools.jar`。

```sh
export CAR_HOST=root@<你的车机IP>
export REMOTE_DIR=/lge/app_rw/borderfix

# 1. 只读诊断（必须先跑，并保持 CarLife / CarPlay 在屏）
./scripts/probe.sh

# 2. 安装并立即注入（默认不会重启 HMI）
./scripts/install.sh

# 3. 配置开机自启（HOOK 路径按你的 root 方式指定）
HOOK=/data/lge/wlan/hook.sh ./scripts/install_hook.sh

# 4. 验证
./scripts/verify.sh
```

### 卸载 / 回滚

```sh
HOOK=/data/lge/wlan/hook.sh ./scripts/uninstall.sh
```

Java agent 无法从运行中的 JVM 卸载，因此回滚后需要**重启车机**才会彻底消失。

## 原理简述

灰白色圆角描边框不是 CarLife 画的，而是车机 HMI 自己在 CarLife 投屏时创建的 `de.vw.mib.widgets.Canvas` 画的九宫格灰白色圆角描边框：

```text
Canvas | de.vw.mib.widgets.Canvas | bounds=2,28,1354,666
  borderImage        = ScaleImage[imageId=1772, insets=40,40,40,40]
  borderImageColor   = 0xffffffff
  borderImageMode    = 0   # 0 = 绘制，-1 = 关闭
  borderImagePadding = -12,-12,-12,-12
```

`border-fix.jar` 通过反射把 `borderImageMode` 改成 `-1`。该 `Canvas` 会随 App-Connect 页面创建/销毁，所以 agent 每 100ms 扫描一次 widget 树，重连后自动重新生效。

更多细节见 [references/technical-notes.md](references/technical-notes.md)、[references/troubleshooting.md](references/troubleshooting.md) 和 [references/validation-record.md](references/validation-record.md)。

## 目录结构

```text
SKILL.md                         给 AI 助手读的完整执行说明（主入口）
boot.sh                          开机自启脚本
assets/agent/
  border-fix.jar                 运行时修复 agent
  probe-readonly.jar             只读诊断探针
  attach-loader.jar              JDK Attach 命令行包装
  src/                           三个组件的源码
scripts/
  probe.sh                       只读诊断
  install.sh                     安装并立即注入
  install_hook.sh                写入开机自启钩子
  remove_hook.sh                 移除开机自启钩子
  verify.sh                      验证
  uninstall.sh                   卸载 / 回滚
references/
  technical-notes.md             HMI 架构、widget 树、Attach 机制、性能
  resource-patch.md              方案二：viewhandler.jar 资源替换
  troubleshooting.md             按症状排查
  validation-record.md           实车数据与版本记录
docs/screenshots/                修复前后对比截图
```

## 风险与边界

- 仅在 **ID.3 / 2976** 上完成实车验证；反射依赖 `de.vw.mib.widgets.Canvas` 和 `set_borderImageMode`，VW 改名后只会失效，不会损坏其它功能。
- 本仓库不包含原厂固件、jar、地图数据，也不包含 SSH 密码、私钥或车机地址。
- 对车机内部进程的任何操作都有风险，请自行评估并确保可接受最坏情况下的恢复成本。

## 致谢

- JDK Attach 注入机制参考社区公开的 CarPlay 全屏方案（`vw-carplay-fullscreen`）。

## License

MIT