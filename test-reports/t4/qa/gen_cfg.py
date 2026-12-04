import json, sys
# usage: gen_cfg.py <outfile> <role> <transport> <peerHost> <peerPort> <listen> <deviceName> <pairingCode> [extra json overrides]
out = sys.argv[1]
cfg = dict(
    role=sys.argv[2], transport=sys.argv[3], peerHost=sys.argv[4],
    peerPort=int(sys.argv[5]), localPort=0, listen=sys.argv[6] == 'true',
    deviceName=sys.argv[7], pairingCode=sys.argv[8],
    heartbeatIntervalMs=1000, heartbeatTimeoutCount=3,
    handshakeTimeoutMs=3000, connectTimeoutMs=3000,
    reconnectBaseDelayMs=300, reconnectMaxDelayMs=3000,
    reconnectMaxAttempts=5, maxPayloadBytes=4096,
)
if len(sys.argv) > 9:
    cfg.update(json.loads(sys.argv[9]))
with open(out, 'w', encoding='utf-8') as f:
    json.dump(cfg, f, ensure_ascii=False, separators=(',', ':'))
print(out, json.dumps(cfg, ensure_ascii=False))
