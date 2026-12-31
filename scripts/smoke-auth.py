"""Run a small end-to-end auth check against a local development server.

Creates one unique UPLOADER account in the configured development database.
"""

import http.cookiejar
import json
import os
import secrets
import urllib.error
import urllib.request


BASE = os.environ.get("APP_BASE_URL", "http://127.0.0.1:8080/api/v1")
cookies = http.cookiejar.CookieJar()
opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookies))


def call(method, path, body=None, token=None):
    headers = {"Accept": "application/json"}
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode("utf-8")
    if token is not None:
        headers["X-CSRF-TOKEN"] = token
    request = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    try:
        response = opener.open(request, timeout=10)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        return response.status, json.load(response)


def csrf():
    status, body = call("GET", "/auth/csrf")
    assert status == 200 and body["code"] == "OK", (status, body)
    return body["data"]["token"]


name = "test_" + secrets.token_hex(6)
password = "development-test-" + secrets.token_hex(8)
token = csrf()
status, body = call("POST", "/auth/register", {"username": name, "displayName": "集成测试", "password": password}, token)
assert status == 201 and body["data"]["role"] == "UPLOADER", (status, body)
status, body = call("POST", "/auth/login", {"username": name, "password": password}, token)
assert status == 200 and body["data"]["user"]["username"] == name, (status, body)
status, body = call("GET", "/users/me")
assert status == 200 and body["data"]["username"] == name, (status, body)
status, body = call("GET", "/admin/users")
assert status == 403 and body["code"] == "ACCESS_DENIED", (status, body)
token = csrf()
status, body = call("POST", "/auth/logout", token=token)
assert status == 200 and body["data"]["loggedOut"], (status, body)
status, body = call("GET", "/users/me")
assert status == 401, (status, body)
print("Auth smoke test passed for", name)
