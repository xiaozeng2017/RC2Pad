# RC2Pad — 把 DJI RC 2 带屏遥控器当成 Xbox 360 手柄

DJI RC 2（带屏遥控器）本来是个封闭的遥控器：Android 系统被改得很深，
USB 只认 DJI 自己的模式，ADB 恒定 offline。

这个项目把它变成一个标准 Xbox 360 手柄，并且——这是最有意思的一块——
**用遥控器自己的喇叭模拟手柄的震动马达**。

没有 root，没有拆机，没有改固件。

---

## 它是怎么跑起来的

```
游戏
  │  XInput
  ▼
ViGEm 虚拟 Xbox 360 手柄（PC 端）
  │  FeedbackReceived → 大/小马达强度
  ▼
AOA（Android Open Accessory）bulk 通道
  │  6 字节帧：'R','M','B','L', large, small
  ▼
遥控器上的网桥 App
  │  解析 → 合成音频 → AudioTrack
  ▼
喇叭发声（225 Hz）
```

摇杆和双波轮反着走：遥控器把 DUML 原始包从 USB 推给 PC，PC 解析出
四轴 + 两个波轮，波轮映射成 LT / RT。

---

## 仓库结构

```
android/        遥控器端 App（纯 Java，无第三方依赖）
  src/local/rc2/bridge/
    MainActivity.java     界面、权限、USB 配件申请
    GamepadService.java   前台服务：读 AOA 下行帧、上行推 RC2A/RC2R
    McuReader.java        读遥控器内部串口（DUML）
    Rumble.java           震动合成（225 Hz 纯音 + 包络 + 看门狗）
    VideoDecoder.java     H.264 下行视频（投屏实验用，可选）
  AndroidManifest.xml
  build.sh                纯命令行构建脚本（aapt2 + javac + d8 + apksigner）

pc/             PC 端接收器（C# / .NET Framework 4.x）
  AoaReceiver_v19.cs      AOA 接收 + ViGEm 手柄 + 震动转发（同步 IO 版）
  RumbleTest2.cs          手动打震动，参数：大马达 小马达 毫秒
  RumbleStop.cs           连发零帧强行停震
  RumbleProbe.cs          XInput 通道探针

docs/
  protocol.md             帧格式、DUML 偏移、AOA 握手
  rumble_reference.py     震动音色的 Python 参考实现（与 APK 一致）
```

---

## 震动音色为什么是 225 Hz

不是我调的，是用户拿频率发生器一格一格试出来的——
225 Hz 单音最接近手机马达那种"嗡嗡"的质感。

试过的错路，写在这里省得别人再走一遍：

- 叠加谐波、4 层正弦 → 听起来像电子音，不像马达
- 叠 300 Hz 当"小马达" → 音高打架，反而更假
- 噪声主导 + 慢速幅度调制 → 像喘气，甚至像女鬼

最后定的做法：**单一 225 Hz，音高全程不动，强弱只靠振幅包络**。
为了在小喇叭上推得动，加了一层 `tanh` 软削波，把正弦压成圆角方波，
音高不变但多出 675 / 1125 Hz 的奇次泛音，响度能上一个台阶。

---

## 关于"停不下来"

第一版有个很蠢的 bug：PC 端震动是边沿触发的，只在数值变化时发一帧，
而 AOA 的 bulk OUT 是异步写——最后一帧"归零"被吞掉，遥控器就永远停在
最大强度上嗡嗡响。

现在有三层保险：

1. PC 端停震时连发 5 帧零
2. PC 端只在马达值**真的变化**时才刷新保活时间戳，2.5 秒没有新变化强制归零（v19）
3. App 端 400 ms 没有新指令强制淡出到 0（v26）；重连后 300 ms 内的帧直接丢弃，
   防止管道里残留的旧帧一上来就被重播

任何一层单独生效都够用。第 3 层最狠：哪怕你把线拔了、程序杀了，
遥控器最多半秒就自己闭嘴。

---

## 两个踩过的坑（v19 / v26 修的）

**异步 OVERLAPPED 的生命周期是错的。** v16 用异步 WinUSB 读写，等待超时返回时
IO 请求其实还挂在内核里，对应的 `OVERLAPPED` 结构体已经出了作用域，GC 一搬就
写坏内存；又没有 `CancelIoEx`，下一轮还 `ResetEvent` 同一个事件，状态越走越乱。
现象就是进程卡死在 WinUSB 调用里，`Stop-Process` 和 `taskkill /F` 都报"句柄无效"，
只能重启电脑。v19 整条链路改成同步 IO，超时交给 `WinUsb_SetPipePolicy`
（读 500 ms、写 400 ms）。

**日志会反噬主线程。** Windows 控制台开了快速编辑模式，鼠标一选中文字，
所有 `Console.WriteLine` 全部阻塞，日志线程卡住、震动线程跟着卡。v19 默认只写
文件（超过 2 MB 自动轮转成 `.old`），要回显就加 `-console` 参数。

---

## 构建

**Android**

```bash
# 需要 Android SDK（build-tools 34、platform android-34）和 JDK 17
bash android/build.sh
```

脚本会自己生成 keystore（首次），产物是 `RC2网桥.apk`。
换自己的签名就把 `keystore.jks` 换掉，密码在脚本里。

**PC**

```bash
csc /target:exe /platform:anycpu /r:Nefarius.ViGEm.Client.dll pc/AoaReceiver_v19.cs
```

需要自己装 [ViGEmBus](https://github.com/nefarius/ViGEmBus) 驱动，
`Nefarius.ViGEm.Client.dll` 从 NuGet 拿，仓库里不放二进制。

---

## 已知限制

- **AOA 切换那一段的源码丢了。** 仓库里没有 `AoaReceiver_v8` 的源码，
  它只做一件事：对 `VID_2CA3&PID_1021` 发 AOA 51/52/53 控制传输，
  把设备切到 `VID_18D1&PID_2D01`。`docs/protocol.md` 里写了握手流程，
  重写大概五十行。
- 设备一旦从配件模式退回 `18D1:4EE7`（Android MIDI 模式），
  只能物理拔插 / 重启遥控器才能回来，主机侧软复位无效。
- ADB 是死的，DJI 封了。别在这上面浪费时间。
- 波轮映射依赖遥控器内部串口，个别固件版本上会读不到（`原包 0`）。

---

## 免责

纯个人折腾项目，跟 DJI 没有任何关系。刷机、装第三方 App 可能影响保修，
自己承担。别拿它做 DJI 不让你做的事。

## License

MIT
