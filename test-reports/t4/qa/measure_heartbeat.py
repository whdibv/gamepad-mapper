import subprocess, time, re, os
ADB = os.environ.get("ADB", "adb")
A = "192.168.0.105:5555"
B = "192.168.0.106:5555"
os.environ["MSYS_NO_PATHCONV"] = "1"

def adb(dev, args):
    return subprocess.run([ADB, "-s", dev] + args, capture_output=True, text=True).stdout

def a_texts():
    adb(A, ["shell", "uiautomator dump //sdcard/ui.xml"])
    xml = adb(A, ["shell", "cat //sdcard/ui.xml"])
    return [t.strip() for t in re.findall(r'text="([^"]*)"', xml) if t.strip()]

def relevant(texts):
    return [t for t in texts if ("心跳" in t or "已连接" in t or "重连" in t or "最近错误" in t)
            and "· 断开后" not in t and "测试包只" not in t]

print("baseline:", relevant(a_texts()), flush=True)
rule = "iptables -A OUTPUT -d 192.168.0.105 -j DROP"
try:
    print("apply:", adb(B, ["shell", "su -c '" + rule + "'"]).strip(), flush=True)
    t0 = time.time()
    detected = None
    for i in range(40):
        texts = relevant(a_texts())
        if any("心跳超时" in t for t in texts):
            detected = (time.time() - t0) * 1000
            print(f"TIMEOUT DETECTED at +{detected:.0f}ms: {texts}", flush=True)
            break
        time.sleep(0.15)
    if detected is None:
        print("NOT DETECTED; last:", relevant(a_texts()), flush=True)
finally:
    print("cleanup:", adb(B, ["shell", "su -c 'iptables -D OUTPUT -d 192.168.0.105 -j DROP'"]).strip(), flush=True)
