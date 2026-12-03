# 协议与偏移

## 一、USB 三种状态

| 状态 | VID:PID | 说明 |
|---|---|---|
| DJI 原生 | `2CA3:1021` | 遥控器正常模式，有 ADB Interface（MI_02），但 ADB 恒 offline |
| AOA 配件 | `18D1:2D01` | 切成功后的状态，MI_00 是 bulk 通道 |
| Android MIDI | `18D1:4EE7` | 掉线中间态，AOA 切换对它无效，只能拔插或重启遥控器 |

配件模式下的接口 GUID：`{3E3B17E1-CCB3-57B7-BE2B-FAEB24A23444}`
bulk IN `0x81`，bulk OUT `0x01`。

## 二、AOA 握手（源码丢失，这里是重写指引）

用 WinUSB / libusb 打开 `2CA3:1021` 的接口，依次发控制传输：

```
1. GET_PROTOCOL   bmRequestType=0xC0 bRequest=52  wValue=0  wIndex=0  读 2 字节
2. SEND_STRING    bmRequestType=0x40 bRequest=52  ...                （可选，发产品名）
3. ACCESSORY_REGISTER   bmRequestType=0x40 bRequest=53 wValue=0 wIndex=0
   data = "aoa"  ← 注意是三个字符，不是 "aoa" 的 ASCII 大写
```

第 3 步成功后设备会重新枚举成 `18D1:2D01`。
用 `libusb_control_transfer` 或 `WinUsb_ControlTransfer` 都行。

> 实测：从 `18D1:4EE7` 发这套东西不会有任何反应，别白费劲。

## 三、下行帧（PC → 遥控器，bulk OUT）

全部小端。

**震动**

```
52 4D 42 4C  LL  SS        'R' 'M' 'B' 'L'  large(0..255)  small(0..255)
```

**视频**（可选功能）

```
56 49 44 30  <uint32 长度>  <H.264 NAL>
'V' 'I' 'D' '0'
```

接收端是流式状态机：读 4 字节窗，命中 magic 就按格式继续读，
没命中就左移一字节重新对齐。

## 四、上行帧（遥控器 → PC）

**RC2A（摇杆，约 2 Hz）**：四轴，中心 1024，半程 660。

**RC2R（DUML 原始包，约 3.3 Hz）**：`cs=6 ci=174`，payload 17 字节。

| 偏移 | 内容 |
|---|---|
| `[5..6]` | 右 X |
| `[7..8]` | 右 Y |
| `[9..10]` | 左 Y |
| `[11..12]` | 左 X |
| `[13..14]` | 波轮 A |
| `[15..16]` | 波轮 B |

波轮中心值 1024，向外推到 0 / 2048，映射成 Xbox 的 LT / RT。

## 五、震动数值怎么来的

ViGEm 的 `IXbox360Controller.FeedbackReceived` 给出
`Xbox360FeedbackReceivedEventArgs`，里面 `LargeMotor` / `SmallMotor`
各是 0..255。

遥控器端取 `max(large, small) / 255` 当音量包络目标值——
两个马达在声音上没法分开，索性取大的那个。
