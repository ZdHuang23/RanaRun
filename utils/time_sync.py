import time
import subprocess
import socket
import struct
from typing import Optional
from rich.console import Console

console = Console()


DEFAULT_NTP_SERVERS = [
    "time1.cloud.tencent.com",
    "time2.cloud.tencent.com",
    "time3.cloud.tencent.com",
    "ntp.tencent.com",
    "ntp.aliyun.com",
]


def _query_single_ntp(ntp_server: str, timeout: float = 2.0) -> Optional[float]:
    """向单个NTP服务器查询时间差（秒），使用标准4时间戳算法扣除网络RTT"""
    NTP_PACKET_FORMAT = "!12I"
    NTP_DELTA = 2208988800
    NTP_QUERY = b'\x1b' + 47 * b'\0'

    client = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    client.settimeout(timeout)
    try:
        t1 = time.time()
        client.sendto(NTP_QUERY, (ntp_server, 123))
        data, _ = client.recvfrom(1024)
        t4 = time.time()
    finally:
        client.close()

    if len(data) < 48:
        return None

    unpacked = struct.unpack(NTP_PACKET_FORMAT, data[:48])
    t2 = unpacked[8] + unpacked[9] / 2.0 ** 32 - NTP_DELTA
    t3 = unpacked[10] + unpacked[11] / 2.0 ** 32 - NTP_DELTA
    # 标准NTP偏移公式: ((t2 - t1) + (t3 - t4)) / 2
    return ((t2 - t1) + (t3 - t4)) / 2.0


def get_ntp_offset(ntp_server: Optional[str] = None) -> Optional[float]:
    """
    获取本地时间与NTP服务器的时间差（秒），默认优先腾讯云NTP，自动依次回退
    """
    servers = [ntp_server] if ntp_server else DEFAULT_NTP_SERVERS
    for srv in servers:
        try:
            # 采样3次取中位数，减小单次网络抖动
            samples = []
            for _ in range(3):
                off = _query_single_ntp(srv, timeout=2.0)
                if off is not None:
                    samples.append(off)
            if samples:
                samples.sort()
                median_offset = samples[len(samples) // 2]
                console.print(f"[green]NTP源 {srv} 同步成功[/green]")
                return median_offset
        except Exception as e:
            console.print(f"[yellow]NTP源 {srv} 失败: {e}[/yellow]")
    return None


def tc_ping(host: str, count: int = 10) -> Optional[float]:
    """
    使用TCP Ping测试到指定主机的延迟，返回平均延迟（毫秒）
    Args:
        host: 目标主机
        count: 测试次数
    Returns:
        平均延迟（毫秒），失败返回None
    """
    try:
        delays = []
        port = 443
        
        for i in range(count):
            start_time = time.time()
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                sock.settimeout(2)
                sock.connect((host, port))
                sock.close()
                end_time = time.time()
                delay_ms = (end_time - start_time) * 1000
                delays.append(delay_ms)
            except Exception:
                delays.append(None)
        
        valid_delays = [d for d in delays if d is not None]
        if not valid_delays:
            return None
        
        avg_delay = sum(valid_delays) / len(valid_delays)
        return avg_delay
    except Exception as e:
        console.print(f"[red]TCP Ping失败: {e}[/red]")
        return None


def _get_https_time_offset() -> Optional[float]:
    """当UDP 123被防火墙拦截时，降级通过HTTPS毫秒级时间戳接口校准时钟"""
    import requests
    endpoints = [
        ("meituan", "https://cube.meituan.com/ipromotion/cube/toc/component/base/getServerCurrentTime", lambda j: float(j["data"]) / 1000.0),
        ("taobao", "https://acs.m.taobao.com/gw/mtop.common.getTimestamp/", lambda j: float(j["data"]["t"]) / 1000.0),
        ("suning", "https://f.m.suning.com/api/ct.do", lambda j: float(j["currentTime"]) / 1000.0),
    ]
    for name, url, extractor in endpoints:
        try:
            t1 = time.time()
            resp = requests.get(url, timeout=2.5)
            t4 = time.time()
            if resp.status_code == 200:
                server_ts = extractor(resp.json())
                offset = server_ts - ((t1 + t4) / 2.0)
                console.print(f"[green]HTTPS时间源 {name} 同步成功[/green]")
                return offset
        except Exception as e:
            console.print(f"[yellow]HTTPS时间源 {name} 失败: {e}[/yellow]")
    return None


def calculate_time_offset(safety_margin_ms: float = 20.0) -> Optional[float]:
    """
    计算抢票发包总时间偏移量（秒）：
    total_offset = NTP钟差(服务器-本地) + 0.5*TCP_RTT(单程传输) - 安全垫(默认20ms)

    使用方式（WebUI与TUI统一）：
    本地发包时刻 = 官方开售时间戳 - total_offset
                = 官方开售时间戳 - NTP钟差 - 0.5*RTT + 安全垫
    确保第1枪抵达服务器时稳稳落在开售后 ~20ms（宁晚20ms，绝不早1ms触发未开售惩罚）。
    """
    console.print("\n[cyan]开始计算时间偏移量...[/cyan]")

    # 1. 获取时钟偏差 (server_time - local_time)
    console.print("[yellow]正在同步NTP时间（优先腾讯云）...[/yellow]")
    ntp_offset = get_ntp_offset()
    if ntp_offset is None:
        console.print("[yellow]UDP NTP不可用，尝试HTTPS毫秒时间源...[/yellow]")
        ntp_offset = _get_https_time_offset()
    if ntp_offset is None:
        console.print("[yellow]所有外部时间源均不可用，回退使用本机系统时间(0ms)[/yellow]")
        ntp_offset = 0.0
    else:
        console.print(f"[green]时钟偏差(服务器-本地): {ntp_offset*1000:.2f}ms[/green]")

    # 2. TCP Ping测试 (RTT)
    console.print("[yellow]正在TCP Ping www.allcpp.cn...[/yellow]")
    tcp_delay_ms = tc_ping("www.allcpp.cn", 10)
    if tcp_delay_ms is None:
        console.print("[red]TCP Ping失败[/red]")
        return None

    one_way_ms = tcp_delay_ms / 2.0
    console.print(f"[green]TCP Ping平均RTT: {tcp_delay_ms:.2f}ms (单程约 {one_way_ms:.2f}ms)[/green]")

    # 3. 计算发包总偏移量：钟差 + 单程延迟 - 安全垫
    total_offset = ntp_offset + (one_way_ms / 1000.0) - (safety_margin_ms / 1000.0)
    console.print(
        f"[cyan]总发包时间偏移量: {total_offset*1000:.2f}ms "
        f"(已预留 +{safety_margin_ms:.0f}ms 安全垫)[/cyan]"
    )

    return total_offset