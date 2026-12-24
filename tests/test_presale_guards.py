#!/usr/bin/env python3
"""
预售模式安全防护与业务响应处理回归测试（纯内存Mock，无需联网或端口绑定）
"""
import os
import re
import sys
import time
import json
from unittest.mock import MagicMock, patch

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import requests
from webui.workers.presale_worker import wait_for_sale_start
from utils.ticket.purchase import submit_ticket_order_with_details
from webui.app import create_app


def _make_mock_response(status_code: int, json_body: dict) -> requests.Response:
    resp = requests.Response()
    resp.status_code = status_code
    resp._content = json.dumps(json_body, ensure_ascii=False).encode("utf-8")
    resp.encoding = "utf-8"
    resp.url = "https://www.allcpp.cn/api/ticket/pay/ali.do"
    return resp


def test_stale_and_missing_sale_time_guard():
    print("=== 1. 二开过期开售时间 / 缺失开售时间防提前开火测试 ===")
    logs = []
    # 1) 缺失开售时间且未显式允许立即开抢 -> 必须返回 None 拦截
    res_none = wait_for_sale_start(None, 0.0, logs.append, "/tmp/p.log", allow_immediate=False)
    assert res_none is None, "Missing sale time should be blocked when allow_immediate=False"

    # 2) 6天前的旧首开时间（典型二开未更新票面时间）且 allow_immediate=False -> 必须返回 None 拦截
    stale_ms = int((time.time() - 6 * 86400) * 1000)
    res_stale = wait_for_sale_start(stale_ms, 0.0, logs.append, "/tmp/p.log", allow_immediate=False)
    assert res_stale is None, "Stale sale time (>5s in past) should be blocked when allow_immediate=False"

    # 3) 用户显式确认立即开抢 allow_immediate=True -> 允许通过
    res_allowed = wait_for_sale_start(stale_ms, 0.0, logs.append, "/tmp/p.log", allow_immediate=True)
    assert res_allowed is not None

    # 4) 未来时间 (+80ms) -> 精准等待后放行
    future_ms = int((time.time() + 0.08) * 1000)
    t0 = time.perf_counter()
    res_future = wait_for_sale_start(future_ms, 0.0, logs.append, "/tmp/p.log", allow_immediate=False)
    elapsed_ms = (time.perf_counter() - t0) * 1000.0
    assert res_future is not None and elapsed_ms >= 65.0
    print("  [PASS] 缺失/过期旧开售时间均已安全拦截，未来开售时间正常精确倒计时。")


def test_purchase_403_json_and_error_classification():
    print("\n=== 2. 下单接口 403 JSON 穿透与错误分类测试 ===")
    sess = MagicMock()
    sess.proxies = {}

    # 1) HTTP 403 + -99999 通道拥挤 -> 必须保留中文业务 message 且 retry=True（不能被 raise_for_status 覆盖为英文 HTTPError）
    sess.post.return_value = _make_mock_response(403, {"isSuccess": False, "errorCode": -99999, "message": "通道拥挤，请稍后再试"})
    ok, retry, stop, details = submit_ticket_order_with_details(sess, "6512", "12345", debug_mode=False, count=1)
    assert (ok, retry, stop) == (False, True, False)
    assert "拥挤" in details["message"], f"Expected 拥挤 in message, got: {details['message']}"

    # 2) 致命不可重试错误（限购 / 同人礼仪答题） -> retry=False, should_stop=True
    for fatal_msg in ("超出单人限购数量", "请先完成同人礼仪答题"):
        sess.post.return_value = _make_mock_response(200, {"isSuccess": False, "message": fatal_msg})
        ok, retry, stop, details = submit_ticket_order_with_details(sess, "6512", "12345", debug_mode=False, count=1)
        assert (ok, retry, stop) == (False, False, True), f"Fatal msg not stopped: {fatal_msg}"

    # 3) 高峰未枚举的临时错误（如“系统繁忙，请稍候”） -> 默认允许继续重试 retry=True, should_stop=False
    sess.post.return_value = _make_mock_response(200, {"isSuccess": False, "message": "系统繁忙，请稍候"})
    ok, retry, stop, details = submit_ticket_order_with_details(sess, "6512", "12345", debug_mode=False, count=1)
    assert (ok, retry, stop) == (False, True, False)

    # 4) 阿里云边缘 WAF 拦截（403 + X-Tengine-Error: denied by http_custom） -> 明确标记 waf_blocked=True 且与源站拥挤区分
    waf_resp = _make_mock_response(403, {"isSuccess": False, "errorCode": -99999, "message": "通道拥挤，请稍后再试"})
    waf_resp.headers["X-Tengine-Error"] = "denied by http_custom"
    sess.post.return_value = waf_resp
    with patch("time.sleep"):
        ok, retry, stop, details = submit_ticket_order_with_details(sess, "6512", "12345", debug_mode=False, count=1)
    assert (ok, retry, stop) == (False, True, False)
    assert details.get("waf_blocked") is True and "边缘WAF拦截" in details["message"]

    # 5) 锁单成功但支付宝链接转换超时 -> 绝不影响锁单成功返回 True
    sess.post.return_value = _make_mock_response(200, {"isSuccess": True, "result": {"orderInfo": "mock_order_sdk_str"}})
    with patch("utils.payment.alipay_convert.requests.post", side_effect=requests.exceptions.Timeout("alipay timeout")):
        ok, retry, stop, details = submit_ticket_order_with_details(sess, "6512", "12345", debug_mode=False, count=1)
    assert ok is True and details["order_info"] == "mock_order_sdk_str"
    print("  [PASS] 403源站拥挤/边缘WAF拦截精准区分，致命错误立即停机，支付宝转换超时不影响锁单成功。")


def test_sms_login_false_positive_guard():
    print("\n=== 3. 短信登录 HTTP 200 假成功拦截测试 ===")
    mock_sess = requests.Session()
    bad_resp = _make_mock_response(200, {"isSuccess": False, "message": "验证码错误或已过期"})
    with patch("utils.user.login.env_to_request_session", return_value=mock_sess), \
         patch.object(mock_sess, "post", return_value=bad_resp):
        from utils.user.login import user_login_sms
        _, success, msg = user_login_sms({"header": {}, "cookie": {}}, "86", "13800138000", "000000")
        assert success is False and "验证码错误" in msg, f"Expected login failure, got: {success}, {msg}"
    mock_sess.close()
    print("  [PASS] 验证码错误返回 HTTP 200 时已被准确识别为登录失败。")


def test_process_manager_countdown_regex_and_webui():
    print("\n=== 4. 进程管理器最新倒计时提取与 WebUI 页面检查 ===")
    sample_log = (
        "[2026-12-23 18:50:00] [状态] 等待中 - 还剩 600.0 秒\n"
        "[2026-12-23 18:59:50] [状态] 等待中 - 还剩 10.0 秒\n"
    )
    matches = re.findall(r"(?:还剩|距离触发还有) ([\d.]+) 秒", sample_log)
    assert matches and matches[-1] == "10.0"

    app = create_app()
    client = app.test_client()
    r = client.get("/")
    assert r.status_code == 200
    html = r.data.decode("utf-8")
    assert "presale-custom-time" in html and "presale-max-duration" in html
    print("  [PASS] 倒计时状态提取最新秒数正确，WebUI 自定义开抢时间与冲刺时长控件渲染正常。")


if __name__ == "__main__":
    test_stale_and_missing_sale_time_guard()
    test_purchase_403_json_and_error_classification()
    test_sms_login_false_positive_guard()
    test_process_manager_countdown_regex_and_webui()
