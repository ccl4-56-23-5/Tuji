# CLP1 协议（途记1.5.8+20）

## 加密和基本字段

保留CLP1文件头和nef-gps-track/1结构。两端运行时提供一致的口令。Windows可添加旧口令，原文件不重新加密。

- 0–3 字节为 ASCII `CLP1`；4–7 字节为大端 PBKDF2 迭代次数 310000；8–23 字节为随机盐；24–35 字节为随机 12 字节 nonce。
- PBKDF2-HMAC-SHA256 输出 32 字节；36 字节头部作 AES-256-GCM AAD，后跟 UTF-8 JSON 密文及 16 字节认证标签。每次导出生成新的盐和 nonce。
- `createdUtcMs`、点的 `t` 均为 UTC 毫秒。`lat` / `lon` 为 WGS84 经纬度，`alt` 为平均海平面高度（MSL，米）或 null。`hacc` 为水平精度米或 null，`speed` 米/秒，`bearing` 度，`provider` 定位提供者。
- `mode=track` 是连续轨迹；`mode=single` 明确表示单个观测可为照片补录作后备，照片 GPS 时间仍用拍摄 UTC。原观测 t 不改变。
- `rawPoints` 保留原始观测，手机停止时通过 `robust-stop-v3` 平滑水平位置到 `points`，保持点数与时刻；手机不输出曲线。

## 1.5.2 可选高度元数据

所有新增字段均为可选。旧文件没有字段时，原有 `alt` 按历史 MSL 语义读取；旧客户端可忽略扩展字段。

| 字段 | 含义 |
| --- | --- |
| `ellipsoidAlt` | 原始 WGS84 椭球高，米；从不直接冒充 `alt` |
| `verticalAccuracy` | 椭球高精度估计，米或 null |
| `altAccuracy` | MSL 高度精度估计，米或 null |
| `altSource` | `provided-msl` / `androidx-msl` / `legacy-msl` / `unknown` / `conversion-failed`；电脑派生点可为 `interpolated-msl` |
| `altProvider` | 被选高度观测的原定位提供者 |
| `altLat` / `altLon` / `altHacc` | 高度观测原位置与水平精度，用于同刻合并的空间相容检查 |
| `altOriginal` | 电脑端平滑/补缺前的高度值，可为 null；避免重导入时重复处理 |
| `altSourceBeforeMs` / `altSourceAfterMs` | 电脑补缺所依赖的前后已知 MSL 时刻 |

手机 `altitudeAcquisition=msl-compat-v1`：优先接受系统有效 MSL，否则调用 AndroidX：API 26–33 使用随库离线重力模型，API 34+ 委托系统转换器。无法转换时保存原始椭球高并保留 `alt=null`。同刻不同提供者的高度只在空间相容时合并，记录高度本身的来源位置。

## 电脑曲线与补缺

`curve.version=pchip-4d-v4`。按时间分别构造纬度、短路径展开的经度及 MSL 高度子曲线，采用既有保形三次 Hermite 插值。外来旧 `curve` 系数不受信任，读入后由有效节点重建。

`alt` 子曲线只使用有 MSL 的观测，不让 `interpolated-msl` 点反过来充当新测量。相邻已知 MSL 超过 120000 毫秒时断开；区段内缺失节点可估算，首尾外、长缺口和整条无高度返回 null。分段端点斜率与 `robust-alt-v2` 海拔平滑也不跨此缺口。水平长间隔匹配仍按既有规则标注 `curve-long-gap`，与高度是否可用分开判断。

电脑派生载荷标记 `altitudeReconstruction=bounded-msl-v1`，保留 `rawPoints` 与 `altOriginal`，缺值补出时标 `interpolated-msl` 和来源时刻。精确命中缺海拔点的照片也走同一补缺判据。120 秒上限只是软件保护策略，估算不能等同实测，陡坡等场景仍可能有误差。

已有派生文件若无法找到原始输入则保持原高度，不反复平滑，并记录 `altitudeInputUnavailable`。用户历史 CLP 文件本身不被修改。旧客户端仍可解析新文件，但会按其自身的旧曲线策略处理；新版缺口保护应使用1.5.8+20电脑端。

## 验证

`qa/clp1_test_vector.json`、`qa/verify_clp1_vector.py` 与 `qa/ClpVectorCheck.java` 验证 Java/Python 加密一致性。采集与曲线回归分别见 `AltitudeRecordingTest.java`和`qa/test_altitude_152.py`。两端 APK/EXE 内公共 UI 必须与源文件逐字节一致。

## 快门标记（1.5.8+20）

CLP1外层与轨迹点结构不变。连续路径可附加独立的顶层数组`shots`，缺省为空。按时间升序，同一毫秒允许不同照片。旧版可忽略这个字段。原始点和轨迹时间轴不包含额外的定位样本。

| 字段 | 含义 |
| --- | --- |
| t | UTC毫秒。相机时间可能只有整秒精度 |
| name | 不含扩展名的照片名，最多128字符 |
| source | wifi为相机事件，snapbridge为下载目录 |
| timeSource | camera为时钟已对齐时的照片元数据，event为手机收到事件时刻，exif为照片原始拍摄时刻 |
| position | sample为与路径节点同刻，estimated为相邻节点之间按时间比例估计，unknown为无坐标 |
| lat、lon | WGS84十进制度。未知位置省略坐标，区间超过120秒或在轨迹外时不估算 |

相机时钟与位置来源分开标注。Wi-Fi使用PTP/IP新对象通知，拍摄后存卡和通知均可能延迟。SnapBridge下载使用JPEG的DateTimeOriginal、SubSecTimeOriginal和OffsetTimeOriginal，缺时区用记录开始时的手机时区，旧版路径缺该信息时用补录时手机时区。跳过无明确时刻、夏令时歧义、非Z fc、未成片和视频。文件主名相同且3秒内到达同一拍摄时间范围的记录合并，优先保留EXIF拍摄时间。照片文件、目录URI、设备标识不导出。
