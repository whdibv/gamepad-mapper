# T4 UDP 晚 bind 修复后的双机复验

修复：`ee8ce07`（D-T4-UDP-1）。两端 APK 哈希一致：`4c64733b3af1ae34b9f5aaf838064421`。

## 环境

- A：`192.168.0.105:5555`，发送端，UDP，`peerPort=19528`、`localPort=0`（跟随 19528）
- B：`192.168.0.106:5555`，接收端，UDP，`peerPort=19528`、`localPort=19528`
- 配对码两端均 `654321`
- 两台都 `tier=ROOT`，A 开启映射监听并独占 `/dev/input/event5`

## 结果

连接状态：A `已连接 · FIX-B`、`重连 0 次`、`最近错误：无`。

发送端 A：
```
route=MAPPED keyCode=97 action=0 exclusive=true
[local→peer] keyCode=97 down=true
route=MAPPED keyCode=97 action=1 exclusive=true
[local→peer] keyCode=97 down=false
```

接收端 B：
```
[remote→inject] keyCode=97 down=true  ok=true tier=ROOT
[remote→inject] keyCode=97 down=false ok=true tier=ROOT
```

结论：真实 evdev 按键经 UDP 跨设备注入成功，修复有效。

注：两台模拟器系统时钟不同步，B 的时间戳比 A 早约 1.7 秒，属正常现象。

## 过程中的两次误判（留作教训）

1. 第一次把 A 的 `localPort` 配成 19529、B 配成 19528。UDP 是对称的，两端必须绑同一端口；配置错误导致 B 收不到 HELLO。
2. 第二次修正端口后，点 B 的「连接」坐标落在了别处，B 实际未进入监听；A 因此反复握手超时。确认界面按钮从「连接」变成「断开」后才算真正监听。

两次都不是产品缺陷，但都会伪装成"修复无效"。设备验收必须先确认：①两端 APK 哈希一致 ②UDP 两端端口对称 ③监听端按钮确实变成「断开」。
