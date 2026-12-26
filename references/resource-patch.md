# 方案二：资源替换（`viewhandler.jar`，治本）

方案一（运行时 `border-fix.jar` 常驻扫描）不改文件，兼容性更好；本页说明另一条保留方案：直接修改资源 JAR，从加载阶段关闭灰白色圆角描边框。

> 两种方案任选其一。切换前先卸载/停用方案一（移除开机自启并重启 HMI），避免重复修改。  
> **需要 root 权限，请在备份原文件后自行在自己的车机上操作，风险自负。**

## 根因

CarLife 投屏画面四周的灰白色圆角描边框来自 `/vw/hmi/Resources/skin1/viewhandler.jar`：

- 类：`generated/de/vw/mib/appui/smartphoneintegration/internal/view/Cm_429C__0.class`
- 在 `initNodeWidgets()` 中，逻辑页面 `CARLIFE_MAIN`（类名 `Cm_429C`）创建一个 `Canvas`，设置 `borderImage`（资源池中的 `BACKGROUNDS_APP_CONNECT_FRAME.PNG`）和 `borderImageMode = 0`（绘制态）。
- 运行时看到 `borderImage` 的 `imageId=1772`、`borderImageMode=0`，所以四周出现灰白色圆角描边框。

## 一字节改法

把 `Cm_429C__0.class` 中该 `Canvas` 初始化代码里 `borderImageMode` 的 `iconst_0` 改为 `iconst_m1`（-1 = 关闭）。HMI 从加载资源起不再画灰白色圆角描边框，后续不需要任何运行时扫描，可以停用 `borderfix` 插件。

> 版本差异：不同车机软件版本的 JAR 内容/类偏移可能不同。不要只按固定偏移盲改；应先在**自己版本的原厂 JAR** 上用 `javap -p -c` 定位 `Canvas` 段的 `borderImageMode` 设置，确认目标指令后再修改，并保留原文件备份。

## 台架验证记录（ID.3 相关版本）

已在台架（本地 QEMU/ICAS3 HMI）验证：

- 修改单个 class 后重新打包 `viewhandler.jar`，通过 initramfs/bind mount 替换后启动 HMI。
- 通过 OSGi 获取 `SmartPhoneIntegration` 的 `AppUIGate`，在 UI 线程调用 `getViewHandler("Cm_429C")`，遍历 `Canvas` 属性确认 `borderImageMode=-1`；截图确认投屏区域四周白线消失。
- 注意：逻辑名 `CARLIFE_MAIN` 对应的 MCF/类名是 `Cm_429C`，调用 `getViewHandler("CARLIFE_MAIN")` 会找不到入口。

**真车部署仍建议由使用者自行验证**：不同软件版本兼容性、只读分区挂载/替换方式、以及失败后的恢复（还原备份并重启 HMI）都需要自行确认。

## 为什么不把补丁 JAR 放进仓库

`viewhandler.jar` 是原厂闭源资源文件，体积大且受版权保护；本仓库不提供原厂 JAR 或修改后的完整 JAR，只保留原理和操作说明。请只在自己的车机副本上操作。

## 与方案一怎么选

| | 方案一：运行时内存修改 | 方案二：资源替换 |
| --- | --- | --- |
| 是否改文件 | 否 | 是（需替换系统 JAR） |
| 是否需要常驻 | 是（每次 HMI 启动注入） | 否 |
| 版本兼容性 | 相对好（反射匹配 widget） | 强依赖固件版本，需先校验 |
| 回滚 | 停用注入，重启 HMI | 还原原 `viewhandler.jar` 并重启 HMI |
| 推荐场景 | 默认首选 | 已确认版本完全匹配、希望彻底免扫描时 |