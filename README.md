# Fake Meter — 用手机替代 Wii Fit U 的 Fit Meter

用一个 Aroma 插件冒充红外计步器，让 **Wii Fit U** 以为你在用原装 Fit Meter；步数、热量、海拔由一部 Android 手机提供。

当前版本：插件 `0.9` · App `1.0`。

> 本项目与任天堂无任何关系。Fit Meter、Wii Fit U 是任天堂的商标，此处仅作兼容性说明之用。

---

## 它解决什么问题

Wii Fit U 的「计步器」功能依赖一块叫 **Fit Meter** 的红外计步器（已停产、二手涨价、纽扣电池、只能存几天数据）。这个项目用两台设备替代它：

| 角色 | 实物 | 说明 |
|---|---|---|
| 假计步器 | Wii U 上的 Aroma 插件 `FakeMeter.wps` | 在游戏进程内接管红外串口，按真机协议应答 |
| 数据源 | Android 手机 App `飞步器` | 记步、算热量、模拟海拔，通过 FTP 把数据交给插件 |

游戏完全不知情：它看到一个「已配对的 Fit Meter」，正常同步、正常记账、正常升挑战。

## 能做什么

- 步数与热量按手机传感器的真实步数走，不是随机数
- 海拔由步数模拟（约 3.5 m / 1000 步），另可手动补记真实爬升（徒步功能）
- 支持 Wii Fit U 里所有和计步器相关的结算：今日消耗、已传输热量、距离挑战（可用步数）、高度挑战（可用海拔）
- 多账户：同一台 Wii U 的多个用户各自独立，互不干扰
- 多手机：一台手机可以喂多个账户；换手机需要「改绑」
- 可选数据源：手机自带计步传感器，或 Health Connect（能拿到运动类型，热量更准）

## 不能做什么

- **海拔不是真测的。** 绝大多数手机没有气压计，海拔是用步数「编」出来的。
- **不能伪造 Fit Meter 的 LCD 界面。** 游戏里那块小屏幕的 12 个页面需要真机的字模数据，本项目不提供。
- 不支持 Wii Fit U 之外的任何游戏。
- 不提供游戏本体、存档或任何任天堂资源。

---

## 安装

### 前置

1. Wii U 已装 **Aroma**（<https://github.com/wiiu-env/Aroma>）
2. SD 卡上有 `wiiu/environments/aroma/plugins/` 目录
3. 建议同时装 **ftpiiu 插件**（<https://github.com/wiiu-env/ftpiiu_plugin>），App 靠它读写主机上的用户资料

### 插件

把编译出来的 `FakeMeter.wps`（或 Release 附件）拷到：

```
sd:/wiiu/environments/aroma/plugins/FakeMeter.wps
```

**同一个目录里只能有一份** FakeMeter 的 `.wps`，否则两个插件同时钩同一个函数，红外链路会乱。

### App

安装编译出来的 APK（包名 `com.avin.fakemeter`，最低 Android 10 / API 29）。

> 换过包名的版本之间数据不互通，历史记录不会迁移。

---

## 使用

### 第一次

1. **Wii U 开机 → 进 Wii Fit U → 到「计步器」页面开始配对**（游戏会进入等待状态）
2. 手机上打开 App，第一次进入会直接弹 **Console IP / 主机 IP** 对话框：填 Wii U 的局域网 IP
   （ftpiiu 固定 21 端口、匿名访问，不需要账号密码）
3. 保存后 App 会自动扫描主机上的用户档案，把 metabolism 与 Mii 点阵拉下来
4. 在 App 里选好「当前主机用户」，点主页的 **同步**，等游戏里的配对流程走完

配对成功后，插件会在主机 SD 卡上给这个账户写一份 `pair.txt` 水印（作用见下）。

> 没填 IP 之前，「历史」「设置」两个选项卡点不动——这是故意的，先把 IP 填了。

### 日常

1. 手机随身带着（App 不需要常驻后台，但**需要允许后台运行**，否则步数会断）
2. 想同步时：进游戏的计步器页面 → 手机上点「同步」

同步是**增量**的：游戏只问「上次同步之后」的分钟窗口，所以数据不会重复计。

### 手动补记徒步（真实爬升）

走路机、爬山这类真实的高差，可以在 App 的 **徒步记录** 里手工补：

- 起点、终点各点一次「读取海拔 → 记入」，中间不能编辑
- 一天一次，记入后不可修改；跨过 0:00 的徒步第二天可以补记终点，高差按两天的步数占比拆开
- 有闸门防作弊：高差每 1 m 至少要 5 步、平均坡度不能超过 600 m/h（爬升）/ 800 m/h（下降）
- 高差 < 3 m 不计

### 配对水印（重要）

Wii Fit U 在配对成功那一刻会把「上次同步时刻」清 0，于是**第一次同步会请求整周 10080 分钟**，并且日值没有任何基线——计步器里配对前的数据会被整块搬进这个账号。原装 Fit Meter 不受影响（新表出厂是空的），但我们的 App 是一份共享数据池喂多个账户，换一次用户就会重演一次。

所以插件在配对时落一份水印 `pair.txt`，之后只对这个账户：

- 配对日之前的日子：不上报（游戏跳过，存档里的旧值保留）
- 配对当天：只报配对之后的增量
- 配对时刻之前的分钟：按「休息」上报，不产生海拔与挑战进度

想反过来（让新账号继承整周历史），删掉该账户目录下的 `pair.txt` 即可。

### 删除计步器注册

游戏里「删除计步器注册」后，插件会在退出游戏时检测到该账户的 `SAMUID` 已为 0，把这个账户的档案目录清空（保留 Mii 名字，这样 App 里还能显示「用户名 - 未配对」）。

### 多账户

每个 Wii U 账户在 SD 卡上有独立目录：

```
sd:/wiiu/fake_meter/users/u<账户ID>/
```

插件按**当前游戏账户**自动路由，不需要手工切换。手机只有一份数据池，同一天的数据可以分别喂给不同账户，热量按各自的代谢率重算。

---

## 常见问题

**同步时提示 "No new data"**
插件只在真有新数据时才应答。今天的数据还没导出、或者已经同步过了，都会这样。等手机那边步数涨了再点一次。

**游戏里「可用海拔」是 0**
先看当天的爬升在 App 里是否非零。注意游戏只请求「上次同步以来」的窗口，一次空应答就会把起点推到当下，窗口外的爬升再也拿不回来——所以**当天有爬升就先传完再同步，同步一次就退出**。

**「已传输热量」显示 0，但今天消耗是对的**
日值走绝对值，游戏只累加相对上次的正差。只有当这次上报值比存档里的更大时才会增加。

**提示「该用户已绑定另一台手机」**
绑定按手机 ID 识别（每次安装生成）。卸载重装、清数据、换手机都会变新 ID，在弹窗里点「改绑本机」即可。

**连不上主机**
- 主机没开机 / IP 不对（主机进游戏或退出游戏时有约 3 秒真空期）
- ftpiiu 插件没启用（日志里会写 "the Aroma FTP plugin is not enabled"）
- 路由器开了 AP 隔离

**时区**
主机不告诉插件自己在哪个时区，插件用「手机导出文件的时刻」和「主机墙钟」反推一次并记在 `console_tz.txt`。如果主机时区与手机相差超过 2 小时，推导会被放弃，需要手工写这个文件。

---

## 从源码构建

仓库里只有三部分：`plugin/`（Aroma 插件）、`android/`（手机 App）、两份文档。插件和 App 互不依赖，可以单独构建。

### 插件

需要 devkitPro 的 devkitPPC + wut，另外两个库要自己编译安装（都是 `make install`，会装进 `$DEVKITPRO`）：

| 依赖 | 装到哪里 | 作用 |
|---|---|---|
| [devkitPro](https://devkitpro.org/wiki/Getting_Started)（devkitPPC + wut） | `$DEVKITPRO` | 交叉编译器与硬件库 |
| [WiiUPluginSystem (WUPS)](https://github.com/wiiu-env/WiiUPluginSystem) | `$DEVKITPRO/wups` | 插件 API、配置菜单、生命周期 |
| [libnotifications](https://github.com/wiiu-env/libnotifications) | `$DEVKITPRO/wums` | 屏幕提示（缺少时 `fm_overlay` 退回 OSScreen，但链接仍需要它） |

```bash
# 1) devkitPro：装完确认 $DEVKITPRO/devkitPPC/bin/powerpc-eabi-gcc 存在

# 2) WUPS
git clone https://github.com/wiiu-env/WiiUPluginSystem.git
cd WiiUPluginSystem && make install && cd ..

# 3) libnotifications
git clone https://github.com/wiiu-env/libnotifications.git
cd libnotifications && make install && cd ..

# 4) 插件
export DEVKITPRO=/opt/devkitpro          # 按自己的安装路径改
export DEVKITPPC=$DEVKITPRO/devkitPPC
cd plugin
make clean && make
# 产物：plugin/FakeMeter.wps
```

Windows 上用 devkitPro 自带的 MSYS2 环境执行同样的命令。验证过的组合是 devkitPPC r45.2 + WUPS 0.9.x；插件版本号在 `plugin/src/main.c` 的 `WUPS_PLUGIN_VERSION`。

`make` 是增量编译，改过头文件或换过工具链请先 `make clean`。

### App

需要 JDK 17（或 21）和 Android SDK Platform 35 + Build-Tools 34+（`compileSdk 35`）。仓库自带 Gradle Wrapper 8.9，第一次运行会自动下载 Gradle。

```bash
cd android
export ANDROID_HOME=/path/to/android-sdk     # 或写进 android/local.properties: sdk.dir=...
./gradlew clean assembleDebug                # Windows: gradlew.bat clean assembleDebug
# 产物：android/app/build/outputs/apk/debug/app-debug.apk
```

> 必须带 `clean`。增量打包会把上一次的中间产物留在 APK 里，体积从 10.5 MB 涨到 20.9 MB。

`android/local.properties` 是机器相关文件，已在 `.gitignore` 里，不要提交。

### 改代码前先看这张表

| 想改什么 | 去哪里 |
|---|---|
| 界面文字（中 / 英） | `android/app/src/main/res/values/strings.xml`、`values-zh/strings.xml` |
| 界面布局、交互 | `MainActivity`、`SettingsActivity`、`HikeActivity`、`HistoryActivity`；控件在 `Ui`、`BarsView`、`ChartView`、`MiiView` |
| 步数 / 热量 / 海拔算法 | `DayStore`（日数据模型）、`AltitudeSim`（海拔模拟）、`MeterFile`（导出给插件的文本）、`HealthConnectSource`（HC 数据源） |
| 同步、FTP、用户扫描 | `SyncManager`、`FtpClient` |
| 插件对游戏的应答 | `plugin/src/meter.c`（协议状态机） |
| 插件路由到哪个账户目录 | `plugin/src/route.cpp` + `main.c` 的 appstart 钩子 |
| 插件配置菜单 | `plugin/src/fm_config.c` |
| 插件读写 SD 卡、日志 | `plugin/src/fm_io.c` |

协议细节、字段含义、为什么这么写，都在 **[TECHNICAL.md](TECHNICAL.md)**；代码注释只解释「这段为什么存在」。

---

## 仓库结构

```
plugin/                      Aroma 插件（C / C++）
├── Makefile                 make clean && make -> FakeMeter.wps
└── src/
    ├── main.c               WUPS 入口、钩子安装、账户路由、心跳
    ├── meter.c              FIT METER 协议状态机（命令解析、应答构造、落盘）
    ├── route.cpp/.h         当前账户 -> 存档 -> users/u<acc>/
    ├── fm_config.c/.h       WUPS 配置菜单与持久化开关
    ├── fm_io.c/.h           SD 文件读写、日志
    ├── fm_capture.c/.h      抓包旁路
    ├── fm_notify.c/.h       系统通知封装
    └── fm_overlay.c/.h      屏幕提示（通知模块 / OSScreen）

android/                     手机 App（Java）
├── settings.gradle          工程配置（单模块 app）
├── build.gradle             AGP 8.7.3
├── gradlew / gradlew.bat    Gradle Wrapper 8.9
└── app/
    ├── build.gradle         compileSdk 35 / minSdk 29 / com.avin.fakemeter
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/avin/fakemeter/      21 个类
        └── res/values{,-zh}/strings.xml  全部界面文案

README.md                    本文件
TECHNICAL.md                 协议与实现细节
LICENSE                      MIT
.gitignore                   构建产物与本机配置
```

---

## 免责声明

本项目仅供**自己拥有正版游戏与主机**的玩家做个人备份/无障碍用途。不包含任何任天堂的代码、资源或密钥，不提供游戏下载。因使用本工具导致的存档异常、账号问题，由使用者自行承担。

代码以 MIT 许可证发布，见 [LICENSE](LICENSE)。`Wii Fit U`、`Fit Meter` 等名称与相关商标归任天堂所有。

---

## 参考资料

### 逆向与调试

- **Ghidra** — <https://github.com/NationalSecurityAgency/ghidra>
- **GhidrAssistMCP** — <https://github.com/symgraph/GhidrAssistMCP>
  Ghidra 的 MCP 扩展（`localhost:8080`），本项目的反编译工作全部通过它驱动：
  `get_function_info` / `search_functions` / `get_xrefs_to` / `get_pseudocode` 等。
- **GhidraRPXLoader**（Maschell）— <https://github.com/Maschell/GhidraRPXLoader>
  让 Ghidra 能加载 Wii U 的 `.rpx` / `.rpl`，并解开导入表（`fix_primary_imports.java`）。
- **Ghidra-GameCube-Loader**（Cuyler36）— <https://github.com/Cuyler36/Ghidra-GameCube-Loader>
  RPXLoader 内置的 Gekko/Broadway/Espresso 处理器定义就来自它。
- **ghidra-gekko-broadway-lang**（aldelaro5）— <https://github.com/aldelaro5/ghidra-gekko-broadway-lang>
  独立的 Gekko/Broadway 语言定义，处理 paired-single 指令时必需。
- **rpl2elf**（Relys）— <https://github.com/Relys/rpl2elf>
  RPXLoader 的底层格式转换依据。

### Wii U 插件与工具链

- **Aroma** — <https://github.com/wiiu-env/Aroma>
  环境加载器，插件运行的前提。
- **WiiUPluginSystem (WUPS)** — <https://github.com/wiiu-env/WiiUPluginSystem>
  插件的 API 与生命周期（`WUPS_PLUGIN_NAME` / `WUPS_USE_STORAGE` / 配置菜单）。
- **wut** — <https://github.com/devkitPro/wut>
  裸机 Wii U 开发库，提供 `OSGetTime` / `OSTicksToCalendarTime` / FSA / VPAD 等。
- **devkitPro** — <https://devkitpro.org>
- **ftpiiu 插件** — <https://github.com/wiiu-env/ftpiiu_plugin>
  App 通过它访问主机 SD 卡上的档案目录。

### Android 侧

- **Health Connect** — <https://developer.android.com/health-and-fitness/guides/health-connect>
  可选的步数/热量/运动类型数据源。
- **Health Connect 数据类型** — <https://developer.android.com/health-and-fitness/guides/health-connect/plan/data-types>
- **`AltitudeConverter`（Android 14+）** — <https://developer.android.com/reference/android/location/AltitudeConverter>
  把椭球高转成海拔高（MSL），保证徒步起终点同口径。

### 游戏内数据

- **Wii Fit U 挑战阶梯**（`ui/fmchallenge/courcedata.jarc`）：
  93 / 136 / 324 / 828 / 2,213 / 3,776（富士山）/ 4,810（勃朗峰）/ 8,848（珠峰）米
- 本项目的全部协议结论均来自对 `Step.rpx`（Wii Fit U，US v81）的静态分析 + 真机抓包对照。
  关键函数地址与字段含义写在 TECHNICAL.md 里；反编译产物与抓包原始记录不随仓库发布。
