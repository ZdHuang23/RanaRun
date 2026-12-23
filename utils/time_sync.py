import time
import socket
import struct
import random
import threading
from urllib.parse import urlparse
from typing import Optional, Callable
from rich.console import Console

console = Console()

NTP_PACKET_FORMAT = "!12I"
NTP_DELTA = 2208988800
NTP_QUERY = b'\x23' + 47 * b'\0'  # LI=0, VN=4, Mode=3 (Client)

DEFAULT_NTP_SERVERS = [
    "time1.cloud.tencent.com",
    "time2.cloud.tencent.com",
    "time3.cloud.tencent.com",
    "ntp.tencent.com",
    "ntp.aliyun.com",
]


def _percentile(sorted_vals: list[float], p: float) -> float:
    """计算已排序列表的分位数 (0.0 <= p <= 1.0)"""
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return sorted_vals[0]
    idx = p * (len(sorted_vals) - 1)
    lo = int(idx)
    hi = min(lo + 1, len(sorted_vals) - 1)
    frac = idx - lo
    return sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac


def parse_and_validate_ntp_packet(
    data: bytes,
    t1: float,
    t4: float,
    max_abs_offset_s: float = 86400.0,
) -> Optional[float]:
    """
    校验NTP响应包合法性并按标准4时间戳计算时钟偏差 ((t2 - t1) + (t3 - t4)) / 2。
    拒绝：长度不足、LI==3(未同步)、非服务端Mode、Stratum不在1..15(含KoD)、零时间戳、t3<t2、超界偏移。
    """
    if not data or len(data) < 48:
        return None

    first_byte = data[0]
    li = (first_byte >> 6) & 0x3
    mode = first_byte & 0x7
    stratum = data[1]

    if li == 3:
        return None
    if mode not in (4, 5):
        return None
    if stratum < 1 or stratum > 15:
        return None

    unpacked = struct.unpack(NTP_PACKET_FORMAT, data[:48])
    raw_t2_sec, raw_t2_frac = unpacked[8], unpacked[9]
    raw_t3_sec, raw_t3_frac = unpacked[10], unpacked[11]

    # 拒绝全零或早于1970年的无效时间戳
    if raw_t2_sec <= NTP_DELTA or raw_t3_sec <= NTP_DELTA:
        return None

    t2 = raw_t2_sec + (raw_t2_frac / (2.0 ** 32)) - NTP_DELTA
    t3 = raw_t3_sec + (raw_t3_frac / (2.0 ** 32)) - NTP_DELTA

    # 服务端发包时间不应早于收包时间
    if t3 < t2 - 1e-3:
        return None

    offset = ((t2 - t1) + (t3 - t4)) / 2.0
    if abs(offset) > max_abs_offset_s:
        return None

    return offset


def query_ntp_server(
    ntp_server: str,
    port: int = 123,
    samples_count: int = 5,
    timeout: float = 1.5,
) -> Optional[dict]:
    """
    预先解析DNS，使用 perf_counter 测量单次UDP往返耗时以避免 DNS 和墙钟跳变污染，
    返回NTP钟差中位数与采样偏差（spread）。
    """
    try:
        addr_info = socket.getaddrinfo(ntp_server, port, socket.AF_INET, socket.SOCK_DGRAM)
        if not addr_info:
            return None
        server_ip = addr_info[0][4][0]
    except Exception as e:
        console.print(f"[yellow]NTP源 {ntp_server} DNS解析失败: {e}[/yellow]")
        return None

    offsets = []
    rtts_ms = []

    for _ in range(samples_count):
        client = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        client.settimeout(timeout)
        try:
            wall_t1 = time.time()
            mono_t1 = time.perf_counter()
            client.sendto(NTP_QUERY, (server_ip, port))
            data, _ = client.recvfrom(1024)
            mono_t4 = time.perf_counter()

            rtt = mono_t4 - mono_t1
            if rtt < 0 or rtt > timeout:
                continue
            wall_t4 = wall_t1 + rtt

            off = parse_and_validate_ntp_packet(data, wall_t1, wall_t4)
            if off is not None:
                offsets.append(off)
                rtts_ms.append(rtt * 1000.0)
        except Exception:
            continue
        finally:
            client.close()

    if not offsets:
        return None

    offsets.sort()
    rtts_ms.sort()
    median_offset = _percentile(offsets, 0.5)
    spread_ms = (offsets[-1] - offsets[0]) * 1000.0

    return {
        "source": ntp_server,
        "ip": server_ip,
        "offset_median_s": median_offset,
        "ntp_spread_ms": spread_ms,
        "ntp_rtt_median_ms": _percentile(rtts_ms, 0.5),
        "samples": len(offsets),
    }


def get_ntp_offset(ntp_server: Optional[str] = None) -> Optional[float]:
    """获取本地时间与NTP服务器的时间差中位数（秒）"""
    res = get_ntp_metrics(ntp_server=ntp_server)
    return res["offset_median_s"] if res else None


def get_ntp_metrics(ntp_server: Optional[str] = None) -> Optional[dict]:
    """获取包含采样偏差的NTP同步指标，默认优先腾讯云NTP，自动回退"""
    servers = [ntp_server] if ntp_server else DEFAULT_NTP_SERVERS
    for srv in servers:
        res = query_ntp_server(srv)
        if res is not None:
            console.print(
                f"[green]NTP源 {srv} ({res['ip']}) 同步成功 "
                f"[样本={res['samples']}, 采样偏差={res['ntp_spread_ms']:.2f}ms][/green]"
            )
            return res
        console.print(f"[yellow]NTP源 {srv} 不可用，尝试下一个...[/yellow]")
    return None


def _get_https_time_metrics() -> Optional[dict]:
    """当UDP 123被拦截时，复用已预热HTTPS连接采样毫秒级时间戳接口"""
    import requests
    endpoints = [
        ("meituan", "https://cube.meituan.com/ipromotion/cube/toc/component/base/getServerCurrentTime", lambda j: float(j["data"]) / 1000.0),
        ("taobao", "https://acs.m.taobao.com/gw/mtop.common.getTimestamp/", lambda j: float(j["data"]["t"]) / 1000.0),
        ("suning", "https://f.m.suning.com/api/ct.do", lambda j: float(j["currentTime"]) / 1000.0),
    ]
    for name, url, extractor in endpoints:
        sess = requests.Session()
        try:
            # 先预热DNS+TCP+TLS握手，不计入t1..t4对称窗口
            parsed = urlparse(url)
            origin = f"{parsed.scheme}://{parsed.netloc}/"
            sess.head(origin, timeout=2.0).close()

            offsets = []
            for _ in range(3):
                wall_t1 = time.time()
                mono_t1 = time.perf_counter()
                resp = sess.get(url, timeout=2.0)
                mono_t4 = time.perf_counter()
                rtt = mono_t4 - mono_t1
                if resp.status_code == 200 and 0 <= rtt <= 2.0:
                    server_ts = extractor(resp.json())
                    wall_mid = wall_t1 + (rtt / 2.0)
                    offsets.append(server_ts - wall_mid)
                resp.close()

            if offsets:
                offsets.sort()
                spread_ms = (offsets[-1] - offsets[0]) * 1000.0
                console.print(f"[green]HTTPS时间源 {name} 同步成功 [采样偏差={spread_ms:.2f}ms][/green]")
                return {
                    "source": f"https:{name}",
                    "offset_median_s": _percentile(offsets, 0.5),
                    "ntp_spread_ms": spread_ms,
                    "samples": len(offsets),
                }
        except Exception as e:
            console.print(f"[yellow]HTTPS时间源 {name} 失败: {e}[/yellow]")
        finally:
            sess.close()
    return None


def measure_tcp_rtt(host: str, port: int = 443, count: int = 10, timeout: float = 2.0) -> Optional[dict]:
    """
    剥离DNS解析与Socket创建/销毁开销，使用 time.perf_counter() 纯净测量TCP握手RTT分布。
    返回：RTT中位数（典型延迟）与RTT波动范围（网络不确定性）。
    """
    try:
        target_ip = socket.gethostbyname(host)
    except Exception as e:
        console.print(f"[red]TCP Ping DNS解析失败 ({host}): {e}[/red]")
        return None

    valid_delays = []
    for _ in range(count):
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(timeout)
        try:
            t0 = time.perf_counter()
            sock.connect((target_ip, port))
            t1 = time.perf_counter()
            valid_delays.append((t1 - t0) * 1000.0)
        except Exception:
            pass
        finally:
            try:
                sock.close()
            except Exception:
                pass

    if not valid_delays:
        return None

    valid_delays.sort()
    median_ms = _percentile(valid_delays, 0.5)
    p10_ms = _percentile(valid_delays, 0.1)
    p90_ms = _percentile(valid_delays, 0.9)
    range_ms = valid_delays[-1] - valid_delays[0]
    iqr_90_10_ms = p90_ms - p10_ms

    return {
        "host": host,
        "ip": target_ip,
        "rtt_median_ms": median_ms,
        "rtt_min_ms": valid_delays[0],
        "rtt_max_ms": valid_delays[-1],
        "rtt_p90_p10_ms": iqr_90_10_ms,
        "rtt_range_ms": range_ms,
        "samples": len(valid_delays),
    }


def tc_ping(host: str, count: int = 10, port: int = 443) -> Optional[float]:
    """兼容旧接口：返回纯净TCP RTT中位数（毫秒）"""
    res = measure_tcp_rtt(host, port=port, count=count)
    return res["rtt_median_ms"] if res else None


def measure_scheduler_error(samples: int = 12, target_sleep_s: float = 0.002) -> dict:
    """实测当前系统的 sleep 休眠与唤醒调度过冲误差（毫秒）"""
    overshoots_ms = []
    for _ in range(samples):
        t0 = time.perf_counter()
        time.sleep(target_sleep_s)
        elapsed = time.perf_counter() - t0
        overshoots_ms.append(max(0.0, (elapsed - target_sleep_s) * 1000.0))

    overshoots_ms.sort()
    return {
        "sched_median_ms": _percentile(overshoots_ms, 0.5),
        "sched_p95_ms": _percentile(overshoots_ms, 0.95),
        "sched_max_ms": overshoots_ms[-1] if overshoots_ms else 0.0,
    }


def measure_time_sync_metrics(
    target_host: str = "www.allcpp.cn",
    target_port: int = 443,
    ntp_server: Optional[str] = None,
    min_clock_guard_ms: float = 5.0,
) -> Optional[dict]:
    """
    分别测量并记录四项独立指标：
    1. RTT 中位数 (rtt_median_ms)：反映典型网络延迟
    2. RTT 波动范围 (rtt_p90_p10_ms / rtt_range_ms)：反映网络稳定性
    3. NTP 采样偏差 (ntp_spread_ms)：反映时钟同步可靠性
    4. 实际调度误差 (sched_p95_ms / sched_max_ms)：反映系统休眠和唤醒精度

    针对严格禁止提前执行的任务：
    不将固定比例的 RTT 倒扣为提前发包量，而是以可信时间源达到目标时间（外加时钟不确定性保护余量）作为执行条件：
    trigger_offset_s = ntp_offset_s - clock_guard_s
    (Worker 计算 local_fire_time = sell_start_time - trigger_offset_s = sell_start_time - ntp_offset_s + clock_guard_s)
    """
    console.print("\n[cyan]开始测量时钟同步与网络/调度指标...[/cyan]")

    # 1. 时钟同步与NTP采样偏差
    console.print("[yellow]正在同步NTP时间（优先腾讯云）...[/yellow]")
    ntp_res = get_ntp_metrics(ntp_server=ntp_server)
    if ntp_res is None and ntp_server is None:
        console.print("[yellow]UDP NTP不可用，尝试预热后的HTTPS毫秒时间源...[/yellow]")
        ntp_res = _get_https_time_metrics()

    if ntp_res is None:
        console.print("[yellow]外部时间源均不可用，回退本机时钟（保守保护余量 15ms）[/yellow]")
        ntp_offset_s = 0.0
        ntp_spread_ms = 15.0
        time_source = "local_fallback"
    else:
        ntp_offset_s = ntp_res["offset_median_s"]
        ntp_spread_ms = ntp_res["ntp_spread_ms"]
        time_source = ntp_res["source"]

    # 2. TCP RTT 中位数与波动范围
    console.print(f"[yellow]正在测量 {target_host}:{target_port} 纯净TCP RTT分布...[/yellow]")
    rtt_res = measure_tcp_rtt(target_host, port=target_port, count=10)
    if rtt_res is None:
        console.print("[red]TCP RTT测量失败[/red]")
        return None

    # 3. 操作系统休眠唤醒调度误差
    sched_res = measure_scheduler_error()

    # 4. 仅针对时钟同步自身的不确定性设置正向保护余量（不按RTT比例倒扣提前量，严守宁晚不早）
    clock_guard_ms = max(min_clock_guard_ms, 0.5 * ntp_spread_ms + 2.0)
    trigger_offset_s = ntp_offset_s - (clock_guard_ms / 1000.0)

    console.print(
        f"[green]1. 时钟偏差(服务器-本地): {ntp_offset_s*1000:.2f}ms | NTP采样偏差: {ntp_spread_ms:.2f}ms (源: {time_source})[/green]\n"
        f"[green]2. TCP RTT中位数: {rtt_res['rtt_median_ms']:.2f}ms | RTT波动(P90-P10): {rtt_res['rtt_p90_p10_ms']:.2f}ms, 极差: {rtt_res['rtt_range_ms']:.2f}ms[/green]\n"
        f"[green]3. 系统调度过冲误差(P95): {sched_res['sched_p95_ms']:.2f}ms | 最大: {sched_res['sched_max_ms']:.2f}ms[/green]\n"
        f"[cyan]4. 严格防早发触发偏移: {trigger_offset_s*1000:.2f}ms (含时钟不确定性保护 +{clock_guard_ms:.2f}ms，不倒扣RTT)[/cyan]"
    )

    return {
        "trigger_offset_s": trigger_offset_s,
        "trigger_offset_ms": trigger_offset_s * 1000.0,
        "ntp_offset_s": ntp_offset_s,
        "ntp_offset_ms": ntp_offset_s * 1000.0,
        "ntp_spread_ms": ntp_spread_ms,
        "time_source": time_source,
        "rtt_median_ms": rtt_res["rtt_median_ms"],
        "rtt_min_ms": rtt_res["rtt_min_ms"],
        "rtt_max_ms": rtt_res["rtt_max_ms"],
        "rtt_p90_p10_ms": rtt_res["rtt_p90_p10_ms"],
        "rtt_range_ms": rtt_res["rtt_range_ms"],
        "sched_median_ms": sched_res["sched_median_ms"],
        "sched_p95_ms": sched_res["sched_p95_ms"],
        "sched_max_ms": sched_res["sched_max_ms"],
        "clock_guard_ms": clock_guard_ms,
    }


def calculate_time_offset() -> Optional[float]:
    """兼容接口：返回用于 (sell_start_time - offset) 的触发偏移量（秒）"""
    metrics = measure_time_sync_metrics()
    return metrics["trigger_offset_s"] if metrics else None


def compute_wait_delay_s(
    delay_ms: float,
    req_elapsed_s: float = 0.0,
    interval_ms: float = 0.0,
    jitter_ms: Optional[float] = None,
    min_delay_ms: float = 10.0,
) -> float:
    """
    计算下一次请求前的休眠时间（秒），消除原版 +30ms 正向偏置，并遵守平台限流下限。
    参数明确定义：
    - delay_ms: 请求完成后的目标等待时间（毫秒）
    - interval_ms: 两次请求开始之间的最小时间间隔（毫秒，可选下限约束）
    - jitter_ms: 对称随机波动半径（毫秒，围绕 0 均匀分布在 [-jitter_ms, +jitter_ms]，均值严格为 0）
    - min_delay_ms: 最小休眠时间保护下限（默认 10ms）
    """
    if jitter_ms is None:
        jitter_ms = min(20.0, max(0.0, delay_ms * 0.2))

    jitter_offset_ms = random.uniform(-jitter_ms, jitter_ms) if jitter_ms > 0 else 0.0
    post_req_wait_s = max(min_delay_ms / 1000.0, (delay_ms + jitter_offset_ms) / 1000.0)

    if interval_ms > 0:
        min_remaining_for_interval_s = max(0.0, (interval_ms / 1000.0) - req_elapsed_s)
        return max(post_req_wait_s, min_remaining_for_interval_s)

    return post_req_wait_s


class AsyncConnectionWarmer:
    """
    与计时主线程彻底解耦的后台连接池预热器：
    - 在独立 daemon 线程中直接操作线程安全的 urllib3 连接池，不并发读写 requests.Session 状态
    - 主计时线程零阻塞（绝不 join 等待网络 I/O）
    - 支持取消信号（cancel_event）：若临近触发或任务取消才完成握手，立即关闭连接不污染连接池
    """

    def __init__(self, session, target_url: str, log_func: Optional[Callable[[str], None]] = None):
        self._session = session
        self._target_url = target_url
        self._log = log_func or (lambda _: None)
        self._cancel_event = threading.Event()
        self._done_event = threading.Event()
        self._started = False
        self._thread: Optional[threading.Thread] = None

    @property
    def started(self) -> bool:
        return self._started

    def start(self, timeout_s: float = 1.2) -> None:
        if self._started or self._session is None or self._cancel_event.is_set():
            return
        self._started = True
        self._thread = threading.Thread(
            target=self._run_warmup,
            args=(timeout_s,),
            name="AsyncTLSWarmer",
            daemon=True,
        )
        self._thread.start()

    def cancel(self) -> None:
        """通知后台预热取消；若在途请求稍后返回将自动关闭释放资源"""
        self._cancel_event.set()

    def _run_warmup(self, timeout_s: float) -> None:
        resp = None
        try:
            if self._cancel_event.is_set():
                return

            parsed = urlparse(self._target_url)
            path = parsed.path or "/"
            adapter = self._session.get_adapter(self._target_url)

            proxies = getattr(self._session, "proxies", None) or {}
            proxy_url = proxies.get(parsed.scheme)
            if proxy_url:
                pool = adapter.proxy_manager_for(proxy_url).connection_from_url(self._target_url)
            else:
                pool = adapter.poolmanager.connection_from_url(self._target_url)

            resp = pool.urlopen(
                "HEAD",
                path,
                headers={"Host": parsed.netloc, "Connection": "keep-alive"},
                preload_content=False,
                retries=False,
                timeout=timeout_s,
            )

            if self._cancel_event.is_set():
                resp.close()
                self._log("[预热] 任务已进入触发区/已取消，丢弃晚到的预热连接")
            else:
                # 读尽空响应并安全归还连接回 urllib3 LifoQueue 连接池
                resp.read()
                resp.release_conn()
                self._log("[预热] 后台连接池预热完成")
        except Exception as e:
            if resp is not None:
                try:
                    resp.close()
                except Exception:
                    pass
            if not self._cancel_event.is_set():
                self._log(f"[预热] 后台预热失败(不影响主计时): {e}")
        finally:
            self._done_event.set()


def wait_until_target_time(
    target_local_ts: float,
    session=None,
    warmup_url: Optional[str] = None,
    log_func: Optional[Callable[[str], None]] = None,
    cancel_event: Optional[threading.Event] = None,
    sched_spin_window_s: float = 0.012,
) -> bool:
    """
    高精度非阻塞目标时刻等待器：
    - 后台异步触发连接预热，绝不阻塞计时循环
    - 最后 2 秒锁定 perf_counter 单调时钟锚点，避免系统时钟微调干扰
    - 严格保证返回时当前可信时间已达到目标时刻（返回 True=正常到达，False=被取消）
    """
    log = log_func or (lambda _: None)
    warmer = AsyncConnectionWarmer(session, warmup_url, log_func=log) if (session and warmup_url) else None

    try:
        now_wall = time.time()
        remaining = target_local_ts - now_wall
        if remaining <= 0:
            return True

        # 锁定单调时钟锚点（长等待期间每5秒重对齐一次墙钟，最后2秒纯单调计时）
        mono_anchor = time.perf_counter()
        target_mono = mono_anchor + remaining
        last_reanchor = mono_anchor
        last_logged_ten = None

        while True:
            if cancel_event is not None and cancel_event.is_set():
                if warmer:
                    warmer.cancel()
                return False

            now_mono = time.perf_counter()
            rem = target_mono - now_mono
            if rem <= 0:
                break

            # 长等待阶段定期重对齐墙钟；进入最后2秒后锁定单调时钟
            if rem > 2.0 and (now_mono - last_reanchor) >= 5.0:
                now_wall = time.time()
                now_mono = time.perf_counter()
                target_mono = now_mono + (target_local_ts - now_wall)
                last_reanchor = now_mono
                rem = target_mono - now_mono
                if rem <= 0:
                    break

            # 在剩余 [0.8s, 3.0s] 窗口异步启动后台连接预热（非阻塞）
            if warmer and not warmer.started and 0.8 <= rem <= 3.0:
                warmer.start(timeout_s=min(1.2, max(0.3, rem - 0.3)))

            # 进入最后 150ms 若预热仍未结束，通知后台丢弃晚到连接，避免竞争
            if warmer and warmer.started and rem <= 0.15:
                warmer.cancel()

            if rem > 60.0:
                time.sleep(min(30.0, rem - 30.0))
            elif rem > 10.0:
                time.sleep(min(5.0, rem - 5.0))
            elif rem > 1.0:
                time.sleep(min(0.2, rem - 0.5))
            elif rem > sched_spin_window_s:
                # 留出 sched_spin_window_s 提前唤醒余量，防止 OS sleep 过冲太多
                time.sleep(max(0.001, (rem - sched_spin_window_s) * 0.5))
            elif rem > 0.0015:
                time.sleep(0.0003)
            else:
                # 最后 <1.5ms 纯单调时钟自旋卡点，严格确保不早于 target_mono 退出
                pass

            if rem > 1.0:
                ten_bucket = int(rem) // 10
                if int(rem) % 10 == 0 and ten_bucket != last_logged_ten:
                    last_logged_ten = ten_bucket
                    log(f"[状态] 等待中 - 还剩 {rem:.1f} 秒")

        return True
    finally:
        if warmer:
            warmer.cancel()