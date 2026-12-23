import requests
import utils.urls
from utils.env2sess import env_to_request_session

def get_login_code(env:dict, country:str, phone:str) -> tuple[bool, str]:
    #使用env创建session，同时携带header和cookie
    session = env_to_request_session(env)
    url = utils.urls.USERBASE_URL_WEB + utils.urls.USER_LOGINCODE_URL.format(country=country, phone=phone)
    
    #get请求，获取验证码
    resp = session.get(url)

    
    if resp.status_code == 200:
        return True, "验证码已发送"
    else:
        # 返回失败状态和服务端响应内容
        try:
            response_text = resp.text
        except:
            response_text = str(resp.content)
        return False, response_text

def user_login_sms(env:dict, country:str, phone:str, code:str) -> tuple[requests.Session, bool, str]:
    #使用env创建session，同时携带header和cookie
    session = env_to_request_session(env)
    url = utils.urls.USERBASE_URL_WEB + utils.urls.USER_SMSLOGIN_URL
    data = {"phone": phone, "country": country, "phoneCode": code}

    #post请求，登录，urlencodedform
    #{
    #    "phone":?,
    #    "country:?",
    #    "phoneCode:?"
    #}
    #以上是请求体格式
    resp = session.post(url, data=data, timeout=10)

    if resp.status_code == 200:
        # 校验服务端业务响应与登录Cookie，防止验证码错误也返回HTTP 200导致“假登录成功”
        try:
            body = resp.json()
            if isinstance(body, dict):
                if body.get("isSuccess") is False:
                    err_msg = body.get("message") or body.get("msg") or str(body)
                    return session, False, f"登录失败: {err_msg}"
                if "token" in body and body["token"] and "token" not in session.cookies:
                    session.cookies.set("token", str(body["token"]), domain=".allcpp.cn")
        except Exception:
            pass

        cookie_names = {c.name.lower() for c in session.cookies}
        if not session.cookies or not any("token" in n or "jsessionid" in n or "uid" in n or "auth" in n for n in cookie_names):
            # 若完全没有任何会话/鉴权cookie，进一步检查响应文本是否含错误提示
            txt = (resp.text or "").strip()
            if any(k in txt for k in ("错误", "失效", "过期", "失败", "不正确", "false")):
                return session, False, f"登录未获取到有效凭证: {txt[:200]}"

        return session, True, "登录成功"
    else:
        # 返回失败状态和服务端响应内容
        try:
            response_text = resp.text
        except:
            response_text = str(resp.content)
        return session, False, response_text