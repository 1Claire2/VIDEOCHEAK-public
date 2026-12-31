"""Exercise module 2 against local MySQL, Redis, and MinIO.

Creates test users and a tiny non-video object; verification is expected to remain
pending until ffprobe is configured, or fail MEDIA_INVALID when it is available.
"""
import http.cookiejar
import json
import os
import secrets
import time
import urllib.error
import urllib.request
import uuid


BASE = os.environ.get("APP_BASE_URL", "http://127.0.0.1:8080/api/v1")


def session():
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))

    def call(method, path, body=None, csrf=None):
        headers = {"Accept": "application/json"}
        data = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body).encode()
        if csrf:
            headers["X-CSRF-TOKEN"] = csrf
        req = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
        try:
            res = opener.open(req, timeout=20)
        except urllib.error.HTTPError as exc:
            res = exc
        with res:
            return res.status, json.load(res)

    csrf = call("GET", "/auth/csrf")[1]["data"]["token"]
    name = "media_" + secrets.token_hex(5)
    password = "development-test-" + secrets.token_hex(8)
    assert call("POST", "/auth/register", {"username": name, "displayName": "媒体测试", "password": password}, csrf)[0] == 201
    assert call("POST", "/auth/login", {"username": name, "password": password}, csrf)[0] == 200
    csrf = call("GET", "/auth/csrf")[1]["data"]["token"]
    return call, csrf


first, token = session()
second, other_token = session()
payload = b"integration test payload"
body = {"clientRequestId": str(uuid.uuid4()), "fileName": "sample.mp4", "sizeBytes": len(payload), "contentType": "video/mp4"}
status, result = first("POST", "/videos/uploads", body, token)
assert status == 201, (status, result)
upload = result["data"]
path = "/videos/uploads/" + upload["uploadId"]
assert upload["missingParts"] == [1] and upload["partCount"] == 1, upload
assert first("POST", "/videos/uploads", body, token)[0] == 200
assert first("POST", "/videos/uploads", dict(body, fileName="different.mp4"), token)[1]["code"] == "UPLOAD_REQUEST_CONFLICT"
assert second("GET", path)[1]["code"] == "UPLOAD_NOT_FOUND"
status, signed = first("POST", path + "/parts/1/url", csrf=token)
assert status == 200, (status, signed)
signed = signed["data"]
headers = {key: values[0] for key, values in signed["requiredHeaders"].items() if key.lower() != "host"}
request = urllib.request.Request(signed["url"], data=payload, headers=headers, method="PUT")
with urllib.request.urlopen(request, timeout=20) as response:
    assert response.status == 200
assert first("GET", path)[1]["data"]["uploadedParts"] == [{"partNumber": 1, "sizeBytes": len(payload)}]
status, completed = first("POST", path + "/complete", csrf=token)
assert status == 202 and completed["data"]["status"] in ("COMPLETING", "VERIFYING"), (status, completed)
assert first("DELETE", path, csrf=token)[1]["code"] == "UPLOAD_STATE_CONFLICT"
assert first("GET", "/videos")[0] == 200

cancel_body = dict(body, clientRequestId=str(uuid.uuid4()))
cancel_id = first("POST", "/videos/uploads", cancel_body, token)[1]["data"]["uploadId"]
cancel_path = "/videos/uploads/" + cancel_id
assert first("DELETE", cancel_path, csrf=token)[0] == 202
for _ in range(6):
    state = first("GET", cancel_path)[1]["data"]["status"]
    if state == "CANCELLED":
        break
    time.sleep(2)
assert state == "CANCELLED", state
if os.environ.get("MEDIA_TEST_TWO_PARTS") == "1":
    multi_body = dict(body, clientRequestId=str(uuid.uuid4()), sizeBytes=upload["partSizeBytes"] + 1)
    multi_id = first("POST", "/videos/uploads", multi_body, token)[1]["data"]["uploadId"]
    multi_path = "/videos/uploads/" + multi_id
    for number, data in ((1, b"0" * upload["partSizeBytes"]), (2, b"1")):
        signed = first("POST", multi_path + f"/parts/{number}/url", csrf=token)[1]["data"]
        headers = {key: values[0] for key, values in signed["requiredHeaders"].items() if key.lower() != "host"}
        with urllib.request.urlopen(urllib.request.Request(signed["url"], data=data, headers=headers, method="PUT"), timeout=60) as response:
            assert response.status == 200
    multi = first("GET", multi_path)[1]["data"]
    assert len(multi["uploadedParts"]) == 2 and multi["missingParts"] == [], multi
    assert first("POST", multi_path + "/complete", csrf=token)[0] == 202
    print("Two-part MinIO upload passed")
print("Media smoke test passed: idempotency, ownership, MinIO PUT/list/complete, cancel")
