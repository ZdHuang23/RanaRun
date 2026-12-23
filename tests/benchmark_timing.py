#!/usr/bin/env python3
"""
离线计时与发包基准验证套件
使用本地模拟 NTP 服务器 + 本地模拟票务 HTTP 服务器（含慢预热阻塞注入）验证：
1. NTP 异常响应包（全零、LI=3、Stratum=0/16、非Server Mode、时间戳倒流）严格拦截
2. 随机延迟计算消除 +30ms 正向偏置
3. 端到端预售触发统计：
   - 提前执行次数（验证宁晚不早原则）
   - P50 / P95 / P99 / 最大时间偏差（验证典型误差、稳定性与异步预热防阻塞能力）
"""
import os
import sys
import time
import struct
import socket
import random
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import requests
from utils.time_sync import (
    NTP_DELTA,
    NTP_PACKET_FORMAT,
    _percentile,
    parse_and_validate_ntp_packet,
    query_ntp_server,
    measure_tcp_rtt,
    measure_scheduler_error,
    compute_wait_delay_s,
    wait_until_target_time,
)


def _float_to_ntp_parts(unix_ts: float) -> tuple[int, int]:
    ntp_ts = unix_ts + NTP_DELTA
    sec = int(ntp_ts)
    frac = int((ntp_ts - sec) * (2.0 ** 32)) & 0xFFFFFFFF
    return sec, frac


def build_ntp_packet(li: int, version: int, mode: int, stratum: int, t2_unix: float, t3_unix: float) -> bytes:
    first_byte = ((li & 0x3) << 6) | ((version & 0x7) << 3) | (mode & 0x7)
    t2_sec, t2_frac = _float_to_ntp_parts(t2_unix) if t2_unix > 0 else (0, 0)
    t3_sec, t3_frac = _float_to_ntp_parts(t3_unix) if t3_unix > 0 else (0, 0)
    header = struct.pack("!BBBbIII", first_byte, stratum, 4, -20, 0, 0, 0x4C4F434C)
    timestamps = struct.pack("!8I", t2_sec, t2_frac, 0, 0, t2_sec, t2_frac, t3_sec, t3_frac)
    return header + timestamps


class MockNTPServer:
    """本地模拟 UDP NTP 服务器，注入固定钟差与微抖动"""

    def __init__(self, clock_offset_s: float = 0.080, jitter_s: float = 0.001):
        self.clock_offset_s = clock_offset_s
        self.jitter_s = jitter_s
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("127.0.0.1", 0))
        self.sock.settimeout(0.2)
        self.port = self.sock.getsockname()[1]
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._serve, daemon=True)

    def server_now(self) -> float:
        return time.time() + self.clock_offset_s

    def start(self):
        self._thread.start()

    def stop(self):
        self._stop.set()
        self._thread.join(timeout=1.0)
        self.sock.close()

    def _serve(self):
        while not self._stop.is_set():
            try:
                data, addr = self.sock.recvfrom(1024)
                if len(data) < 48:
                    continue
                jitter = random.uniform(-self.jitter_s, self.jitter_s)
                t2 = self.server_now() + jitter
                time.sleep(0.0005)
                t3 = self.server_now() + jitter
                pkt = build_ntp_packet(li=0, version=4, mode=4, stratum=2, t2_unix=t2, t3_unix=t3)
                self.sock.sendto(pkt, addr)
            except socket.timeout:
                continue
            except OSError:
                break


def test_ntp_packet_validation():
    print("=== 1. NTP 响应包合法性校验测试 ===")
    now = time.time()

    # 1) 全零 48 字节包（之前会算出 -22亿秒）
    assert parse_and_validate_ntp_packet(b"\x00" * 48, now, now + 0.01) is None
    # 2) LI=3 (时钟未同步)
    pkt_li3 = build_ntp_packet(li=3, version=4, mode=4, stratum=2, t2_unix=now, t3_unix=now)
    assert parse_and_validate_ntp_packet(pkt_li3, now, now + 0.01) is None
    # 3) Stratum=0 (Kiss-o'-Death) 与 Stratum=16
    pkt_s0 = build_ntp_packet(li=0, version=4, mode=4, stratum=0, t2_unix=now, t3_unix=now)
    pkt_s16 = build_ntp_packet(li=0, version=4, mode=4, stratum=16, t2_unix=now, t3_unix=now)
    assert parse_and_validate_ntp_packet(pkt_s0, now, now + 0.01) is None
    assert parse_and_validate_ntp_packet(pkt_s16, now, now + 0.01) is None
    # 4) Mode=3 (Client包而非Server包)
    pkt_m3 = build_ntp_packet(li=0, version=4, mode=3, stratum=2, t2_unix=now, t3_unix=now)
    assert parse_and_validate_ntp_packet(pkt_m3, now, now + 0.01) is None
    # 5) 服务端时间戳倒流 t3 < t2 - 1ms
    pkt_back = build_ntp_packet(li=0, version=4, mode=4, stratum=2, t2_unix=now + 1.0, t3_unix=now)
    assert parse_and_validate_ntp_packet(pkt_back, now, now + 0.01) is None
    # 6) 合法包 (+85ms 偏移)
    pkt_ok = build_ntp_packet(li=0, version=4, mode=4, stratum=2, t2_unix=now + 0.090, t3_unix=now + 0.090)
    off = parse_and_validate_ntp_packet(pkt_ok, now, now + 0.010)
    assert off is not None and abs(off - 0.085) < 1e-3, f"Unexpected offset: {off}"
    print("  [PASS] 全零包 / LI=3 / KoD(Stratum=0,16) / Mode错误 / 时间倒流 均已严格拦截，合法包解析精确。")


def test_delay_zero_bias():
    print("\n=== 2. 随机延迟零偏置验证 ===")
    samples = [compute_wait_delay_s(delay_ms=70.0) * 1000.0 for _ in range(5000)]
    mean_ms = sum(samples) / len(samples)
    min_ms = min(samples)
    max_ms = max(samples)
    print(f"  设定 delay_ms=70.0ms -> 5000次采样均值: {mean_ms:.2f}ms (区间: [{min_ms:.2f}ms, {max_ms:.2f}ms])")
    assert abs(mean_ms - 70.0) < 0.8, f"Bias too large: {mean_ms}"
    assert min_ms >= 10.0
    print("  [PASS] 已消除原版 +30ms 正向偏置。")


def test_end_to_end_timing_benchmark(rounds: int = 40):
    print(f"\n=== 3. 本地模拟服务器离线触发基准测试 (共 {rounds} 轮，其中半数注入 2.0s 预热卡死故障) ===")
    simulated_offset_s = 0.080  # 模拟本地比服务器慢 80ms
    ntp_srv = MockNTPServer(clock_offset_s=simulated_offset_s, jitter_s=0.001)
    ntp_srv.start()

    arrival_records = []
    slow_warmup_flag = {"inject_slow": False}

    class MockTicketHandler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            pass

        def do_HEAD(self):
            # 模拟连接预热接口：当 inject_slow=True 时故意卡住 2.0s，测试是否会阻塞计时主线程
            if slow_warmup_flag["inject_slow"]:
                time.sleep(2.0)
            self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_POST(self):
            # 以模拟服务器的真实标准时钟记录请求抵达时刻
            arrival_server_ts = ntp_srv.server_now()
            length = int(self.headers.get("Content-Length", "0"))
            body = self.rfile.read(length) if length > 0 else b""
            arrival_records.append(arrival_server_ts)
            resp = b'{"isSuccess": true}'
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(resp)))
            self.end_headers()
            self.wfile.write(resp)

    http_srv = ThreadingHTTPServer(("127.0.0.1", 0), MockTicketHandler)
    http_port = http_srv.server_address[1]
    http_thread = threading.Thread(target=http_srv.serve_forever, daemon=True)
    http_thread.start()

    try:
        # 1) 使用重构后的模块采集四维指标
        ntp_res = query_ntp_server("127.0.0.1", port=ntp_srv.port, samples_count=5)
        assert ntp_res is not None
        rtt_res = measure_tcp_rtt("127.0.0.1", port=http_port, count=10)
        assert rtt_res is not None
        sched_res = measure_scheduler_error()

        ntp_offset_s = ntp_res["offset_median_s"]
        ntp_spread_ms = ntp_res["ntp_spread_ms"]
        clock_guard_ms = max(5.0, 0.5 * ntp_spread_ms + 2.0)
        trigger_offset_s = ntp_offset_s - (clock_guard_ms / 1000.0)

        print(
            f"  [实测指标] 钟差中位数={ntp_offset_s*1000:.2f}ms (真实注入=+80.00ms), "
            f"NTP采样偏差={ntp_spread_ms:.2f}ms, 时钟保护垫=+{clock_guard_ms:.2f}ms\n"
            f"             TCP RTT中位数={rtt_res['rtt_median_ms']:.2f}ms (波动P90-P10={rtt_res['rtt_p90_p10_ms']:.2f}ms), "
            f"调度P95误差={sched_res['sched_p95_ms']:.2f}ms"
        )

        base_url = f"http://127.0.0.1:{http_port}/"
        fire_deltas_ms = []
        server_arrival_deltas_ms = []

        for idx in range(rounds):
            # 偶数轮正常预热，奇数轮故意让预热阻塞 2000ms（且剩余等待时间设为 ~0.9s 以触发预热窗口）
            inject_slow = (idx % 2 == 1)
            slow_warmup_flag["inject_slow"] = inject_slow
            wait_lead_s = 0.90 if idx < 8 else 0.06  # 前8轮覆盖预热窗口(含2s慢预热注入)，其余快速采样调度分布

            sess = requests.Session()
            try:
                arrival_records.clear()
                sale_server_ts = ntp_srv.server_now() + wait_lead_s
                target_local_ts = sale_server_ts - trigger_offset_s

                wait_until_target_time(
                    target_local_ts=target_local_ts,
                    session=sess,
                    warmup_url=base_url,
                )

                # 记录本地发包时刻对应的真实标准时间偏差
                fire_server_ts = ntp_srv.server_now()
                fire_deltas_ms.append((fire_server_ts - sale_server_ts) * 1000.0)

                resp = sess.post(f"{base_url}buy", json={"seq": idx}, timeout=2.0)
                assert resp.status_code == 200 and len(arrival_records) == 1
                server_arrival_deltas_ms.append((arrival_records[0] - sale_server_ts) * 1000.0)
            finally:
                sess.close()

        fire_sorted = sorted(fire_deltas_ms)
        arr_sorted = sorted(server_arrival_deltas_ms)
        early_fire_count = sum(1 for d in fire_deltas_ms if d < 0)
        early_arrival_count = sum(1 for d in server_arrival_deltas_ms if d < 0)

        print("\n  [离线统计报表 - 服务端真实到达时间 vs 官方开售时间 (单位: ms)]")
        print(f"  - 总测试轮数       : {rounds} (含预热卡死2000ms故障注入轮次)")
        print(f"  - 提前到达次数     : {early_arrival_count} 次 (本地提前发包次数: {early_fire_count} 次)")
        print(f"  - 最小时间偏差     : +{arr_sorted[0]:.2f} ms")
        print(f"  - P50 时间偏差     : +{_percentile(arr_sorted, 0.50):.2f} ms (本地发包 P50: +{_percentile(fire_sorted, 0.50):.2f} ms)")
        print(f"  - P95 时间偏差     : +{_percentile(arr_sorted, 0.95):.2f} ms (本地发包 P95: +{_percentile(fire_sorted, 0.95):.2f} ms)")
        print(f"  - P99 时间偏差     : +{_percentile(arr_sorted, 0.99):.2f} ms (本地发包 P99: +{_percentile(fire_sorted, 0.99):.2f} ms)")
        print(f"  - 最大时间偏差     : +{arr_sorted[-1]:.2f} ms (本地发包 Max: +{fire_sorted[-1]:.2f} ms)")

        assert early_arrival_count == 0, f"Detected {early_arrival_count} early arrivals!"
        assert arr_sorted[-1] < 100.0, f"Unexpected blocking detected: max={arr_sorted[-1]:.2f}ms"
        print("  [PASS] 0 次提前执行，且 2000ms 慢预热故障注入对主计时线程 0 阻塞！")
    finally:
        http_srv.shutdown()
        http_srv.server_close()
        ntp_srv.stop()


if __name__ == "__main__":
    test_ntp_packet_validation()
    test_delay_zero_bias()
    test_end_to_end_timing_benchmark(rounds=40)
