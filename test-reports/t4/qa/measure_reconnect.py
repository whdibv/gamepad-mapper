import subprocess, time, re, sys, os
ADB = os.environ.get("ADB", "adb")
A = "192.168.0.105:5555"
B = "192.168.0.106:5555"
os.environ["MSYS_NO_PATHCONV"] = "1"

def adb(dev, args):
    return subprocess.run([ADB, "-s", dev] + args, capture_output=True, text=True).stdout

def a_state(dev):
    adb(dev, ["shell", "uiautomator dump //sdcard/ui.xml"])
    xml = adb(dev, ["shell", "cat //sdcard/ui.xml"])
    texts = re.findall(r'text="([^"]*)"', xml)
    conn = [t for t in texts if t.startswith("已连接 ·")]
    rec = [t for t in texts if "重连" in t and "次" in t]
    return (conn[0] if conn else None, rec[0] if rec else None)

print("baseline A:", a_state(A), flush=True)
t0 = time.time()
adb(B, ["shell", "input tap 109 752"])   # 断开
time.sleep(0.2)
adb(B, ["shell", "input tap 109 752"])   # 连接（重新监听）
restore_ms = (time.time() - t0) * 1000
print(f"B restored at +{restore_ms:.0f}ms", flush=True)

connected_at = None
for i in range(40):
    conn, rec = a_state(A)
    n = 0
    if rec:
        m = re.search(r"重连\s*(\d+)\s*次", rec)
        if m:
            n = int(m.group(1))
    if conn and n >= 5:
        connected_at = (time.time() - t0) * 1000
        print(f"RECONNECTED at +{connected_at:.0f}ms state={conn} counter={rec}", flush=True)
        break
    time.sleep(0.2)
if connected_at is None:
    print("NOT RECONNECTED within window; last:", a_state(A), flush=True)
    sys.exit(1)
