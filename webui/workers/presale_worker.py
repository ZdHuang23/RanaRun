"""
预售模式抢票工作进程
"""
import json
import time
import random
import os
import sys
from datetime import datetime

# 添加项目根目录到路径
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))

from utils.env2sess import env_to_request_session
from utils.ticket.purchase import submit_ticket_order_with_details
from utils.notification.yhchat import create_notifier_from_config
from utils.time_sync import compute_wait_delay_s, wait_until_target_time
from utils.urls import BASE_URL_WEB


def get_random_delay_ms(base_delay_ms: int, jitter_ms: float = None) -> float:
    """
    生成无正向偏置的请求后休眠时间（秒），围绕 base_delay_ms 对称波动。
    """
    return compute_wait_delay_s(delay_ms=float(base_delay_ms), jitter_ms=jitter_ms)


def get_ticket_info(session, ticket_id, log_func, event_id=None):
    """
    通过 get_ticket_type_list 获取目标票种详细信息（含准确的 sellStartTime）
    """
    try:
        if event_id:
            from utils.ticket.check import get_ticket_type_list
            ticket_data = get_ticket_type_list(session, str(event_id), 0.2)
            if ticket_data and isinstance(ticket_data, dict):
                if "result" in ticket_data and ticket_data.get("isSuccess"):
                    ticket_list = ticket_data.get("result", {}).get("ticketTypeList", [])
                else:
                    ticket_list = ticket_data.get("ticketTypeList", [])
                for t in ticket_list:
                    if str(t.get("id")) == str(ticket_id):
                        return t
        return None
    except Exception as e:
        log_func(f"获取票种信息失败: {e}")
        return None


def wait_for_sale_start(sell_start_time_ms, time_offset, log_func, log_file, session=None, warmup_url=None, allow_immediate=False):
    """
    等待到开售时间（连接预热在独立后台线程异步执行，绝不阻塞计时主线程）
    Args:
        sell_start_time_ms: 开售时间（毫秒时间戳）
        time_offset: 触发偏移（秒，local_fire_ts = sell_start_ts - time_offset）
        log_func: 日志函数
        log_file: 日志文件路径
        session: 可选的 requests.Session，供后台线程异步预热底层连接池
        warmup_url: 预热目标 URL（默认 BASE_URL_WEB）
        allow_immediate: 当开售时间缺失或已过时是否允许立即开抢（防二开旧时间戳误触发提前刷封IP）
    Returns:
        实际本地触发时间（秒时间戳），若因安全保护拦截则返回 None
    """
    if not sell_start_time_ms:
        if not allow_immediate:
            log_func("[安全拦截] 未获取到有效开售时间，且未勾选允许立即开抢，已停止进程以防提前刷封IP！请手动填写开抢时间。")
            return None
        log_func("未设置未来开售时间（已确认立即开抢），立即开始抢票")
        return time.time()

    sell_start_time = sell_start_time_ms / 1000.0
    adjusted_sell_start = sell_start_time - time_offset
    current_time = time.time()

    sell_start_str = datetime.fromtimestamp(sell_start_time).strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]
    adjusted_str = datetime.fromtimestamp(adjusted_sell_start).strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]

    log_func(f"目标开售时间: {sell_start_str}")
    log_func(f"本地目标触发时间(严守宁晚不早): {adjusted_str}")

    wait_seconds = adjusted_sell_start - current_time
    if wait_seconds > 0:
        log_func(f"[状态] 等待中 - 还剩 {wait_seconds:.1f} 秒")
        target_warmup_url = warmup_url if warmup_url is not None else BASE_URL_WEB
        wait_until_target_time(
            target_local_ts=adjusted_sell_start,
            session=session,
            warmup_url=target_warmup_url,
            log_func=log_func,
        )
        log_func("[状态] 等待结束 - 达到可信目标时间，立即发包")
    else:
        past_sec = abs(wait_seconds)
        if past_sec > 5.0 and not allow_immediate:
            log_func(
                f"[安全拦截] 目标开售时间 ({sell_start_str}) 已过去 {past_sec:.1f} 秒！"
                f"若是二开沿用了首开旧时间，请在页面手动填写本次开抢时间（或确认立即开抢）。已安全停止防封IP。"
            )
            return None
        log_func(f"开售时间已过 {past_sec:.3f} 秒（已确认立即开抢），立即开始抢票")

    return adjusted_sell_start


def presale_worker(config: dict, process_id: str):
    """
    预售模式抢票工作进程
    """
    # 日志文件路径 - 使用绝对路径
    script_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    log_dir = os.path.join(script_dir, "logs")
    os.makedirs(log_dir, exist_ok=True)
    log_file = os.path.join(log_dir, f"presale_{process_id}.log")

    def log(message):
        timestamp = time.strftime("%Y-%m-%d %H:%M:%S")
        log_msg = f"[{timestamp}] {message}"
        print(log_msg)
        with open(log_file, "a", encoding="utf-8") as f:
            f.write(log_msg + "\n")

    # 初始化云湖通知器
    notifier = create_notifier_from_config(config)
    if notifier.enabled:
        log("云湖通知已启用")

    session = None
    proxy_pool = None
    try:
        log(f"预售模式进程 {process_id} 启动")
        log(f"配置: {json.dumps(config, ensure_ascii=False)}")

        # 加载环境
        env_file = config.get("env_file")
        if not env_file or not os.path.exists(env_file):
            log(f"错误: 环境文件不存在 {env_file}")
            return

        with open(env_file, "r", encoding="utf-8") as f:
            env = json.load(f)

        # 创建会话
        session = env_to_request_session(env)
        log("会话创建成功")

        # 获取配置
        event_id = config.get("event_id", "")
        ticket_id = config.get("ticket_id")
        config_sell_start_ms = config.get("sell_start_time", 0) or None
        custom_presale_time_str = (config.get("presale_time") or "").strip()
        allow_immediate = bool(config.get("allow_immediate", False))
        max_duration_min = float(config.get("max_duration_min", 3.0))  # 预售冲刺最长持续时间（默认3分钟防刷封IP）
        purchaser_ids = config.get("purchaser_ids", "")
        ticket_count = config.get("count", 1)  # 前端使用count
        delay_ms = config.get("delay", 150)  # 请求完成后的等待时间 delay_ms
        burst_delay_ms = config.get("burst_delay", 70)  # 爆发模式请求后等待时间
        interval_ms = config.get("interval_ms", 0)  # 可选：两次请求开始间的最小间隔 interval_ms
        jitter_ms = config.get("jitter_ms", None)  # 可选：对称随机波动半径 jitter_ms
        time_offset = config.get("time_offset", 0)  # 时间偏移(秒)
        debug_mode = config.get("debug_mode", False)
        presale_mode = config.get("presale_mode", "merge")
        # 猛攻模式配置
        aggressive_mode = config.get("aggressive_mode", False)
        aggressive_delay_ms = config.get("aggressive_delay", 50)  # 猛攻延迟(毫秒)
        aggressive_count = config.get("aggressive_count", 20)  # 猛攻次数
        
        # 代理池配置（优先使用传入的配置，如果没有则使用全局配置）
        proxy_type = config.get("proxy_type", "none")
        proxy_config = config.get("proxy_config", {})

        if proxy_type == "none":
            # 从全局配置获取
            try:
                from utils.config import get_current_proxy_config
                current_proxy = get_current_proxy_config()
                proxy_type = current_proxy.get("type", "none")
                proxy_config = current_proxy.get("config", {})
                if proxy_type != "none":
                    log(f"[代理] 使用全局配置: 类型={proxy_type}")
            except Exception as e:
                log(f"获取全局代理配置失败: {e}")

        # 初始化代理池
        proxy_pool = None
        if proxy_type != "none":
            try:
                from utils.proxy.proxy_pool import get_proxy_pool
                proxy_pool = get_proxy_pool(process_id, proxy_type, proxy_config)
                if proxy_pool:
                    log(f"[代理池] 已启动，类型={proxy_type}，缓存区目标大小: 3个代理")
                    # 等待代理池预热
                    time.sleep(2)
                    status = proxy_pool.get_status()
                    log(f"[代理池] 当前缓存状态: {status['valid_count']}/{status['target_size']} 个有效代理")
                else:
                    log(f"[代理] 代理已禁用或未配置")
            except Exception as e:
                log(f"[代理池] 启动失败: {e}")

        # 兼容旧版本：获取巨量代理API URL用于下单函数
        juliang_api_url = ""
        if proxy_type == "juliang":
            juliang_api_url = proxy_config.get("api_url", "")

        if not ticket_id:
            log("错误: 未设置票种ID")
            return

        log(f"票种ID: {ticket_id}")
        log(f"购买数量: {ticket_count}")
        log(f"抢票延迟: {delay_ms}ms")
        log(f"爆发延迟: {burst_delay_ms}ms")
        log(f"时间偏移: {time_offset*1000:.2f}ms")
        if aggressive_mode:
            log(f"猛攻模式: 启用 (延迟{aggressive_delay_ms}ms, 次数{aggressive_count})")
        if proxy_pool:
            log(f"[代理池] 已启用，优先从缓存获取代理")

        # 解析购买者ID
        purchaser_id_list = [pid.strip() for pid in purchaser_ids.split(",") if pid.strip()]

        # 获取票种信息，提取开售时间（支持手动指定的开抢时间覆盖接口旧时间，适配二开场景）
        custom_sell_start_ms = None
        if custom_presale_time_str:
            try:
                dt = datetime.strptime(custom_presale_time_str, "%Y-%m-%d %H:%M:%S")
                custom_sell_start_ms = int(dt.timestamp() * 1000)
                log(f"使用自定义/确认的开抢时间: {custom_presale_time_str}")
            except ValueError:
                log(f"错误: 自定义开抢时间格式不正确 ({custom_presale_time_str})，应为 YYYY-MM-DD HH:MM:SS")
                return

        log("正在获取票种信息...")
        ticket_info = get_ticket_info(session, ticket_id, log, event_id=event_id)
        if ticket_info:
            ticket_name = ticket_info.get("ticketName") or ticket_info.get("name", "")
            log(f"票种名称: {ticket_name}")

        if custom_sell_start_ms:
            sell_start_time_ms = custom_sell_start_ms
        elif ticket_info and ticket_info.get("sellStartTime"):
            sell_start_time_ms = ticket_info.get("sellStartTime")
        else:
            sell_start_time_ms = config_sell_start_ms

        # 等待到开售时间（传入session用于后台连接预热）
        start_time = wait_for_sale_start(
            sell_start_time_ms,
            time_offset,
            log,
            log_file,
            session=session,
            allow_immediate=allow_immediate,
        )
        if start_time is None:
            return
        burst_mode_end_time = start_time + 2  # 爆发模式持续2秒
        deadline_time = time.time() + max(30.0, max_duration_min * 60.0) if max_duration_min > 0 else None

        log(f"开始抢票... 前2秒使用爆发模式({burst_delay_ms}ms)，之后使用正常模式({delay_ms}ms)")
        log(f"实际开抢时间: {time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(start_time))}")

        # 初始化抢票循环变量
        order_count = 0
        success_count = 0  # 成功订单数（分离模式下可能有多单）
        aggressive_remaining = 0  # 剩余猛攻次数
        in_aggressive_mode = False  # 是否在猛攻模式中

        # 分离模式：需要抢ticket_count单；合并模式：只需成功1单
        target_success = ticket_count if presale_mode == "split" else 1

        log(f"目标：成功抢购 {target_success} 单")

        last_req_elapsed_s = 0.0
        consecutive_out_of_stock = 0

        while success_count < target_success:
            try:
                cycle_start_mono = time.perf_counter()
                current_time = time.time()

                if deadline_time is not None and current_time >= deadline_time:
                    log(f"[超时保护] 预售冲刺已达上限 {max_duration_min:.1f} 分钟仍未抢到，自动停止以保护IP不被封禁（如需捡漏请改用低频回流模式）")
                    break

                # 判断是否在爆发模式时间内（开抢后2秒内）
                in_burst_mode = current_time < burst_mode_end_time

                # 计算本次请求后等待时间（开售15秒后若连续20次余票不足，自动降频至1200ms温和探测防刷封IP）
                if in_aggressive_mode:
                    target_delay_ms = aggressive_delay_ms
                    mode_text = f"猛攻模式(剩余{aggressive_remaining}次)"
                elif in_burst_mode:
                    target_delay_ms = burst_delay_ms
                    mode_text = "爆发模式"
                elif consecutive_out_of_stock >= 20 and (current_time - start_time) >= 15.0:
                    target_delay_ms = max(1200, delay_ms)
                    mode_text = "售罄降频保护"
                else:
                    target_delay_ms = delay_ms
                    mode_text = "正常模式"

                actual_sleep_ms = 0.0
                if order_count > 0:
                    planned_sleep_s = compute_wait_delay_s(
                        delay_ms=float(target_delay_ms),
                        req_elapsed_s=last_req_elapsed_s,
                        interval_ms=float(interval_ms),
                        jitter_ms=float(jitter_ms) if jitter_ms is not None else None,
                    )
                    sleep_t0 = time.perf_counter()
                    time.sleep(planned_sleep_s)
                    actual_sleep_ms = (time.perf_counter() - sleep_t0) * 1000.0

                # 检查是否需要从代理池获取新代理（预热好的代理）
                if proxy_pool and (order_count % 5 == 0 or not session.proxies):
                    try:
                        cached_proxy = proxy_pool.get_proxy()
                        if cached_proxy:
                            session.proxies = cached_proxy
                            log(f"[代理池] 切换到缓存代理: {cached_proxy['http'][:40]}...")
                    except Exception as e:
                        log(f"[代理池] 获取代理失败: {e}")

                # 提交订单并精确测量 HTTP 请求耗时
                req_t0 = time.perf_counter()
                if presale_mode == "split" and purchaser_id_list:
                    purchaser_id = purchaser_id_list[success_count % len(purchaser_id_list)]
                    result, retry, should_stop, details = submit_ticket_order_with_details(session, ticket_id, purchaser_id, debug_mode, 1, notifier, juliang_api_url)
                else:
                    result, retry, should_stop, details = submit_ticket_order_with_details(session, ticket_id, purchaser_ids, debug_mode, ticket_count, notifier, juliang_api_url)
                req_end_mono = time.perf_counter()

                last_req_elapsed_s = req_end_mono - req_t0
                req_ms = last_req_elapsed_s * 1000.0
                cycle_ms = (req_end_mono - cycle_start_mono) * 1000.0
                log(
                    f"[{mode_text}] 第{order_count+1}次请求 | "
                    f"请求耗时: {req_ms:.1f}ms | 休眠耗时: {actual_sleep_ms:.1f}ms | 周期耗时: {cycle_ms:.1f}ms"
                )

                order_count += 1
                
                # 检查是否应该停止（限购等情况）
                if should_stop:
                    message = details.get("message", "") if details else ""
                    log(f"检测到限购或不可重试错误: {message}")
                    log("停止抢票")
                    break

                # 检查是否需要切换代理（请求频繁或失败）
                if proxy_pool and details:
                    message = details.get("message", "")
                    # 请求频繁、ACL、连接失败等情况都切换代理
                    if any(kw in message for kw in ["频繁", "acl", "custom", "proxy", "连接"]):
                        try:
                            log(f"[代理池] 检测到'{message[:20]}...'，切换到新代理")
                            new_proxy = proxy_pool.get_proxy()
                            if new_proxy:
                                session.proxies = new_proxy
                                log(f"[代理池] 已切换到新代理: {new_proxy['http'][:40]}...")
                        except Exception as e:
                            log(f"[代理池] 切换代理失败: {e}")

                # 检查是否需要进入猛攻模式（仅对源站通道拥挤触发，排除边缘WAF拦截）
                message = details.get("message", "") if details else ""
                is_waf_blocked = bool(details.get("waf_blocked")) if details else False
                if aggressive_mode and not in_aggressive_mode and not result and not is_waf_blocked:
                    if "拥挤" in message:
                        in_aggressive_mode = True
                        aggressive_remaining = aggressive_count
                        log(f"[猛攻模式] 检测到通道拥挤，启动猛攻模式！高速重试{aggressive_count}次")

                # 如果在猛攻模式中，递减计数
                if in_aggressive_mode:
                    aggressive_remaining -= 1
                    if aggressive_remaining <= 0:
                        in_aggressive_mode = False
                        log("[猛攻模式] 高速重试次数用完，恢复正常模式")

                if result:
                    success_count += 1
                    pay_url = details.get("pay_url") if details else None
                    order_info = details.get("order_info") if details else None
                    log(f"第 {success_count}/{target_success} 单抢票成功！共尝试 {order_count} 次")
                    if in_aggressive_mode:
                        log("[猛攻模式] 下单成功，退出猛攻模式")
                        in_aggressive_mode = False
                        aggressive_remaining = 0
                    if order_info:
                        log(f"订单信息: {order_info}")
                    if pay_url:
                        log(f"支付链接: {pay_url}")
                    else:
                        # 如果没有支付链接，尝试生成
                        try:
                            from utils.payment.alipay_convert import AiliPay
                            alipay = AiliPay()
                            pay_url = alipay.convert_alipay_to_h5(order_info)
                            if pay_url:
                                log(f"支付链接: {pay_url}")
                        except Exception as e:
                            log(f"支付链接生成失败: {e}")

                    # 发送抢票成功通知
                    try:
                        if notifier.enabled:
                            notifier.notify_purchase_success("预售抢票", f"票种ID: {ticket_id}", pay_url, order_info)
                    except Exception:
                        pass  # 通知失败不影响抢票

                    # 如果已达到目标，退出循环
                    if success_count >= target_success:
                        break

                    # 分离模式下，抢下一单前稍微延迟
                    if presale_mode == "split":
                        log("等待1秒后抢下一单...")
                        time.sleep(1)
                else:
                    # 检查是否是余票不足
                    if "余票" in message or "库存" in message or "售罄" in message:
                        consecutive_out_of_stock += 1
                        if consecutive_out_of_stock <= 5 or consecutive_out_of_stock % 10 == 0:
                            log(f"[余票不足] {message} (连续 {consecutive_out_of_stock} 次)")
                        if in_aggressive_mode:
                            in_aggressive_mode = False
                            aggressive_remaining = 0
                            log("[猛攻模式] 余票不足，退出猛攻模式")
                        if consecutive_out_of_stock == 20 and (time.time() - start_time) >= 15.0:
                            log("[降频保护] 已连续20次提示余票不足且开售已满15秒，自动降频至 1200ms 温和探测防封IP")
                    else:
                        consecutive_out_of_stock = 0
                        if message:
                            log(f"[重试中] 第{order_count}次未成功: {message}")

                    if not retry:
                        log(f"无需重试，抢票失败 (尝试 {order_count} 次)")
                        if details and details.get("message"):
                            log(f"失败原因: {details['message']}")
                        break

                    if order_count % 10 == 0:
                        log(f"已尝试 {order_count} 次...")

            except Exception as e:
                log(f"下单异常: {e}")
                time.sleep(1)

        if success_count == 0:
            log(f"抢票结束，未成功。共尝试 {order_count} 次")
        elif success_count < target_success:
            log(f"抢票结束，部分成功。成功 {success_count}/{target_success} 单，共尝试 {order_count} 次")
        else:
            log(f"抢票成功！共成功 {success_count} 单，尝试 {order_count} 次")

    except Exception as e:
        log(f"进程异常: {e}")
        import traceback
        log(traceback.format_exc())
    finally:
        if session is not None:
            try:
                session.close()
            except Exception:
                pass
        # 停止代理池
        try:
            if proxy_pool:
                from utils.proxy.proxy_pool import stop_proxy_pool
                stop_proxy_pool(process_id)
                log("[代理池] 已停止")
        except Exception:
            pass


if __name__ == "__main__":
    # 测试
    test_config = {
        "env_file": "environment_test.json",
        "ticket_id": "1234",
        "purchaser_ids": "123,456",
        "count": 1,
        "delay": 150,
        "burst_delay": 70,
        "debug_mode": True
    }
    presale_worker(test_config, "test")
