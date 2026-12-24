import requests
import json
import time
import random
from rich.console import Console
from rich.panel import Panel
from rich.syntax import Syntax
from utils.signer.gen import generate_signature
from utils.urls import PAY_TICKET_URL, BASE_URL_WEB

# 创建 console 实例用于输出
console = Console()


def check_ip_blocked(response: requests.Response, result: dict) -> bool:
    """
    检查是否IP被风控 (ACL)
    注意：必须是403状态码 + 包含acl/custom关键字才是ACL
    只有403可能是登录过期或其他问题
    Args:
        response: HTTP响应
        result: 解析后的JSON结果
    Returns:
        True: IP被ACL风控, False: 正常
    """
    # 必须是403状态码
    if response.status_code != 403:
        return False
    
    # 检查返回内容中是否包含acl和custom关键字
    if isinstance(result, dict):
        message = str(result.get("message", "")).lower()
        response_text = json.dumps(result, ensure_ascii=False).lower()
        
        # 必须同时包含acl和custom关键字
        if ("acl" in message and "custom" in message) or \
           ("acl" in response_text and "custom" in response_text):
            return True
    
    return False


def wait_if_ip_blocked(response: requests.Response, result: dict, debug_mode: bool = False, notifier=None) -> bool:
    """
    如果IP被风控，等待10分钟后重试
    Args:
        response: HTTP响应
        result: 解析后的JSON结果
        debug_mode: 是否开启调试模式
        notifier: 可选的通知器，用于发送ACL通知
    Returns:
        True: IP被风控已等待, False: 正常
    """
    if check_ip_blocked(response, result):
        console.print("\n[bold red]⚠️ 警告：IP已被风控！[/bold red]")
        console.print("[yellow]检测到403错误且响应中包含acl/custom关键字[/yellow]")
        console.print("[yellow]等待10分钟后重试...[/yellow]")
        
        if debug_mode:
            console.print(f"[调试]响应状态码: {response.status_code}")
            console.print(f"[调试]响应内容: {json.dumps(result, ensure_ascii=False, indent=2)}")
        
        # 发送ACL通知
        if notifier and hasattr(notifier, 'enabled') and notifier.enabled:
            try:
                notifier.notify_acl_blocked(wait_minutes=10)
            except Exception:
                pass  # 通知失败不影响主流程
        
        # 等待10分钟
        for i in range(600, 0, -1):
            if i % 60 == 0:
                console.print(f"[dim]剩余等待时间: {i//60}分钟[/dim]")
            time.sleep(1)
        
        console.print("[green]等待结束，继续重试...[/green]")
        return True
    
    return False


def generate_signature_params(ticket_type_id: str) -> dict:
    """
    生成签名参数
    """
    charset = "ABCDEFGHJKMNPQRSTWXYZ"
    nonce = ''.join(random.choices(charset, k=5))
    timestamp = int(time.time() * 1000)
    sign = generate_signature(timestamp, nonce, ticket_type_id)
    
    return {
        "nonce": nonce,
        "timeStamp": str(timestamp),
        "sign": sign
    }


def submit_ticket_order(session: requests.Session, ticket_id: str, purchaser_id: str, debug_mode: bool = False, count: int = 1) -> tuple[bool, bool, bool]:
    """
    提交购票订单（增加响应提示处理、随机延迟）
    Args:
        session: 请求会话
        ticket_id: 票种ID
        purchaser_id: 购买者ID
        debug_mode: 是否开启调试模式
        count: 购买数量，默认为1
    Returns:
        (是否成功, 是否需要重试, 是否应该停止)
    """
    result, retry, should_stop, _ = submit_ticket_order_with_details(session, ticket_id, purchaser_id, debug_mode, count)
    return result, retry, should_stop


def submit_ticket_order_with_details(session: requests.Session, ticket_id: str, purchaser_id: str, debug_mode: bool = False, count: int = 1, notifier=None, juliang_api_url: str = "") -> tuple[bool, bool, bool, dict]:
    """
    提交购票订单（增加响应提示处理、随机延迟），返回详细信息包括支付链接
    Args:
        session: 请求会话
        ticket_id: 票种ID
        purchaser_id: 购买者ID
        debug_mode: 是否开启调试模式
        count: 购买数量，默认为1
        notifier: 可选的通知器，用于发送ACL通知
        juliang_api_url: 巨量代理API地址，用于请求频繁时切换代理
    Returns:
        (是否成功, 是否需要重试, 是否应该停止, 详细信息字典)
    """
    retry_count = 0
    details = {
        "success": False,
        "pay_url": None,
        "order_info": None,
        "message": None,
        "raw_response": None
    }
    
    try:
        # 初始化巨量代理管理器
        from utils.proxy.juliang_proxy import get_juliang_manager
        juliang_manager = get_juliang_manager(juliang_api_url)

        # 调试输出：仅在开启调试模式时打印代理管理器状态，避免高频抢票时多余终端I/O开销
        if debug_mode:
            console.print(f"[dim][调试] 巨量代理API URL: {juliang_api_url[:50] if juliang_api_url else '未配置'}...[/dim]")
            console.print(f"[dim][调试] 巨量代理管理器已配置: {juliang_manager.is_configured()}[/dim]")
            console.print(f"[dim][调试] 当前session代理: {session.proxies if session.proxies else '无'}[/dim]")

        # 如果配置了巨量代理，确保session使用代理
        if juliang_manager.is_configured():
            # 检查是否需要获取/更换代理
            need_new_proxy = False
            if not session.proxies:
                # session没有设置代理，需要获取
                need_new_proxy = True
                console.print("[yellow][巨量代理] session未设置代理，获取新代理...[/yellow]")
            elif juliang_manager.is_proxy_expiring():
                # 代理即将过期，需要更换
                need_new_proxy = True
                console.print("[yellow][巨量代理] 代理即将过期，更换新代理...[/yellow]")

            if need_new_proxy:
                new_proxy = juliang_manager.fetch_proxy()
                if new_proxy:
                    session.proxies = new_proxy
                    console.print(f"[green][巨量代理] 已设置代理: {new_proxy['http'][:40]}...[/green]")
                else:
                    console.print("[red][巨量代理] 获取代理失败[/red]")

        # 生成签名参数
        sign_params = generate_signature_params(ticket_id)

        # 构造请求数据
        request_data = {
            "timeStamp": sign_params["timeStamp"],
            "nonce": sign_params["nonce"],
            "sign": sign_params["sign"],
            "ticketTypeId": ticket_id,
            "count": count,
            "purchaserIds": purchaser_id
        }

        # 调试输出：显示当前使用的代理
        if debug_mode:
            if session.proxies:
                proxy_info = session.proxies.get('http', '无')
                console.print(f"[dim][调试] 使用代理: {proxy_info[:50]}...[/dim]")
            else:
                console.print(f"[dim][调试] 未使用代理[/dim]")

        response = session.post(BASE_URL_WEB+PAY_TICKET_URL, json=request_data, timeout=3.5)

        # 检查是否IP被风控
        try:
            result = response.json()
            details["raw_response"] = result
        except:
            result = {}

        # 调试模式：始终打印响应状态和内容摘要
        if debug_mode:
            console.print(f"[dim][调试] HTTP状态码: {response.status_code}[/dim]")
            console.print(f"[dim][调试] 响应摘要: {str(result)[:200]}...[/dim]")

        # 检查阿里云边缘 ESA / Tengine WAF 响应头拦截（如 X-Tengine-Error: denied by http_custom）
        resp_headers = getattr(response, "headers", None) or {}
        tengine_err = str(resp_headers.get("X-Tengine-Error", "")).strip()
        if response.status_code == 403 and tengine_err:
            raw_msg = str(result.get("message") or "") if isinstance(result, dict) else ""
            details["waf_blocked"] = True
            details["message"] = f"[边缘WAF拦截: {tengine_err}] {raw_msg or '请求被边缘网关拒绝'}"
            if debug_mode:
                console.print(f"[bold red][调试] {details['message']}[/bold red]")
            if juliang_manager.is_configured():
                new_proxy = juliang_manager.rotate_proxy()
                if new_proxy:
                    session.proxies = new_proxy
                else:
                    time.sleep(0.6)
            else:
                time.sleep(1.0)
            return False, True, False, details

        # 检查是否IP被风控(ACL)
        if check_ip_blocked(response, result):
            console.print("\n[bold red]⚠️ 警告：IP已被风控(ACL)！[/bold red]")

            # 配置了巨量代理时，立即切换代理而不是等待
            if juliang_manager.is_configured():
                console.print("[yellow][ACL] 检测到ACL，立即切换代理...[/yellow]")
                new_proxy = juliang_manager.rotate_proxy()
                if new_proxy:
                    session.proxies = new_proxy
                    console.print(f"[green][巨量代理] ACL后已切换到新代理: {new_proxy['http'][:40]}...[/green]")
                    console.print(f"[green][巨量代理] 新代理有效期: {juliang_manager.proxy_remain_seconds}秒[/green]")
                else:
                    console.print("[red][巨量代理] 获取新代理失败[/red]")

                # 发送ACL通知
                if notifier and hasattr(notifier, 'enabled') and notifier.enabled:
                    try:
                        notifier.notify_acl_blocked(wait_minutes=0)  # 不等待，直接切换
                    except Exception:
                        pass

                return False, True, False, details  # 重试，使用新代理
            else:
                # 没有配置巨量代理，执行原等待逻辑
                console.print("[yellow]未配置巨量代理，执行等待...[/yellow]")
                wait_if_ip_blocked(response, result, debug_mode, notifier)
                return False, True, False, details  # 需要重试

        # 仅当服务端未返回标准业务JSON时才按HTTP状态码抛异常（避免 403 + {"errorCode":-99999,"message":"通道拥挤"} 被跳过业务分支）
        has_business_json = isinstance(result, dict) and ("message" in result or "isSuccess" in result or "errorCode" in result)
        if not has_business_json:
            response.raise_for_status()

        # 处理响应提示
        message = str(result.get("message") or "") if isinstance(result, dict) else str(result)
        details["message"] = message

        # 1. 明确不可重试的致命终止错误（限购/重复/未答题/未登录/已下架结束）
        fatal_keywords = ("限购", "已购买", "重复", "实名", "答题", "礼仪", "未登录", "请先登录", "已结束", "已停售", "下架", "不存在")
        if any(kw in message for kw in fatal_keywords):
            if debug_mode:
                console.print(f"[yellow][调试][不可重试错误] {message}[/yellow]")
            return False, False, True, details

        elif "拥挤" in message or (isinstance(result, dict) and result.get("errorCode") == -99999):
            retry_count += 1
            if not details["message"]:
                details["message"] = "通道拥挤，请稍后再试"
            if debug_mode:
                console.print(f"[yellow][调试][通道拥挤] 抢票通道拥挤({response.status_code})，快速重试[/yellow]")
            return False, True, False, details
        elif "超时" in message:
            if debug_mode:
                console.print(f"[red][调试][下单报错] 请求超时，继续重试[/red]")
            return False, True, False, details
        elif "余票" in message or "库存" in message or "售罄" in message:
            if debug_mode:
                console.print(f"[yellow][调试][下单报错] 可用库存不足: {message}[/yellow]")
            return False, True, False, details
        elif "开票时间未到" in message or "未开始" in message or "未开售" in message or "未到" in message:
            if debug_mode:
                console.print(f"[yellow][调试][下单报错] 开票时间未到，30ms后快速重试...[/yellow]")
            # 仅短等待30ms后立即补枪，避免原版1秒罚站错过开票窗口
            time.sleep(0.03)
            return False, True, False, details
        elif "频繁" in message:
            if debug_mode:
                console.print(f"[yellow][调试][请求频繁] 请求过于频繁，处理退避/切代理...[/yellow]")
            console.print(f"[yellow][请求频繁] 检测到请求过于频繁...[/yellow]")

            # 配置了巨量代理时立即强制更换
            if juliang_manager.is_configured():
                console.print(f"[yellow][巨量代理] 正在获取新代理...[/yellow]")
                new_proxy = juliang_manager.rotate_proxy()
                if new_proxy:
                    session.proxies = new_proxy
                    console.print(f"[green][巨量代理] 已切换到新代理: {new_proxy['http'][:40]}...[/green]")
                else:
                    console.print(f"[red][巨量代理] 获取新代理失败，退避0.6秒后重试...[/red]")
                    time.sleep(0.6)
            else:
                # 无代理时采用 0.6s 短退避降频（避免原版死睡5秒直接错过整个开票窗口）
                console.print(f"[yellow]未配置动态代理，退避 0.6 秒后继续重试...[/yellow]")
                time.sleep(0.6)

            return False, True, False, details
        elif result.get("isSuccess") == True:
            if debug_mode:
                console.print(f"[green][调试][下单成功] 抢票成功！[/green]")
                # 使用 Syntax 高亮显示 JSON
                result_json = json.dumps(result, ensure_ascii=False, indent=2)
                syntax = Syntax(result_json, "json", theme="monokai", line_numbers=False)
                console.print(Panel(syntax, title="响应内容", border_style="green"))
            
            details["success"] = True
            
            # 获取 orderInfo 并转换为支付链接
            try:
                order_info = result.get("result", {}).get("orderInfo", "")
                details["order_info"] = order_info
                if order_info:
                    from utils.payment.alipay_convert import AiliPay
                    alipay = AiliPay()
                    pay_url = alipay.convert_alipay_to_h5(order_info)
                    details["pay_url"] = pay_url
                    console.clear()
                    console.print(f"\n[bold cyan]{'='*60}[/bold cyan]")
                    console.print(f"[bold blue][支付链接] {pay_url}[/bold blue]")
                    console.print(f"[bold yellow][提示] 请复制链接到浏览器打开支付，或打开手机 ALLCPP APP 支付[/bold yellow]")
                    console.print(f"[bold cyan]{'='*60}[/bold cyan]\n")
            except Exception as e:
                if debug_mode:
                    console.print(f"[red][调试][支付链接转换失败] {e}[/red]")
            
            return True, False, False, details
        else:
            if debug_mode:
                console.print(f"[red][调试][未分类响应] {message}[/red]")
                result_json = json.dumps(result, ensure_ascii=False, indent=2)
                syntax = Syntax(result_json, "json", theme="monokai", line_numbers=False)
                console.print(Panel(syntax, title="响应内容", border_style="red"))
            # 服务端高峰期未枚举的临时错误（如“系统繁忙/请稍后”）默认允许继续重试，避免首枪误退出
            return False, True, False, details
    except Exception as e:
        details["message"] = str(e)
        if debug_mode:
            console.print(f"[red][调试][下单失败] 提交订单失败: {e}[/red]")
        return False, True, False, details
