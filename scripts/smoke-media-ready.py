"""Upload a generated valid video and wait for READY on a local development server."""
import http.cookiejar
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid


BASE = os.environ.get("APP_BASE_URL", "http://127.0.0.1:8080/api/v1")
config = dict(line.split("=", 1) for line in Path(".env").read_text(encoding="utf-8").splitlines() if "=" in line and not line.startswith("#"))
ffprobe = Path(config["FFPROBE_PATH"])
ffmpeg = ffprobe.with_name("ffmpeg.exe")
assert ffmpeg.is_file(), ffmpeg

with tempfile.TemporaryDirectory() as directory:
    video_file = Path(directory) / "short.mp4"
    subprocess.run([
        str(ffmpeg), "-hide_banner", "-loglevel", "error", "-y",
        "-f", "lavfi", "-i", "color=c=blue:s=320x240:r=25",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100",
        "-t", "2", "-c:v", "mpeg4", "-c:a", "aac", str(video_file),
    ], check=True)
    payload = video_file.read_bytes()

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
            response = opener.open(req, timeout=20)
        except urllib.error.HTTPError as exc:
            response = exc
        with response:
            return response.status, json.load(response)

    csrf = call("GET", "/auth/csrf")[1]["data"]["token"]
    name = "ready_" + secrets.token_hex(5)
    password = "development-test-" + secrets.token_hex(8)
    assert call("POST", "/auth/register", {"username": name, "displayName": "视频联调", "password": password}, csrf)[0] == 201
    assert call("POST", "/auth/login", {"username": name, "password": password}, csrf)[0] == 200
    csrf = call("GET", "/auth/csrf")[1]["data"]["token"]
    body = {"clientRequestId": str(uuid.uuid4()), "fileName": "short.mp4", "sizeBytes": len(payload), "contentType": "video/mp4"}
    status, started = call("POST", "/videos/uploads", body, csrf)
    assert status == 201, (status, started)
    path = "/videos/uploads/" + started["data"]["uploadId"]
    signed = call("POST", path + "/parts/1/url", csrf=csrf)[1]["data"]
    headers = {key: values[0] for key, values in signed["requiredHeaders"].items() if key.lower() != "host"}
    with urllib.request.urlopen(urllib.request.Request(signed["url"], data=payload, headers=headers, method="PUT"), timeout=20) as response:
        assert response.status == 200
    assert call("POST", path + "/complete", csrf=csrf)[0] == 202

    for _ in range(20):
        current = call("GET", path)[1]["data"]
        if current["status"] in ("READY", "FAILED"):
            break
        time.sleep(2)
    assert current["status"] == "READY", current
    video_id = current["videoId"]
    video = call("GET", "/videos/" + video_id)[1]["data"]
    assert video["status"] == "PENDING_REVIEW" and 1900 <= video["durationMs"] <= 2100, video
    assert video["videoCodec"] == "mpeg4" and video["audioTracks"], video
    if os.environ.get("REVIEW_TEST") == "1":
        for _ in range(20):
            task_status, task_response = call("GET", "/videos/" + video_id + "/review-task")
            if task_status == 200 and task_response["data"]["status"] in ("SUCCEEDED", "FAILED"):
                break
            time.sleep(2)
        assert task_status == 200 and task_response["data"]["status"] == "SUCCEEDED", (task_status, task_response)
        print("RabbitMQ review task succeeded:", task_response["data"]["taskId"],
              "stage:", task_response["data"]["currentStage"])
    source_status, source = call("GET", "/videos/" + video_id + "/source-url")
    assert source_status == 200, (source_status, source)
    with urllib.request.urlopen(source["data"]["url"], timeout=20) as response:
        assert response.read() == payload
    assert call("GET", "/videos")[1]["data"]["total"] == 1
    assert call("DELETE", "/videos/" + video_id, csrf=csrf)[0] == 202
    for _ in range(10):
        detail_status, detail = call("GET", "/videos/" + video_id)
        if detail_status == 404:
            break
        time.sleep(2)
    assert detail_status == 404 and detail["code"] == "VIDEO_NOT_FOUND", (detail_status, detail)
    print("Real video reached READY, was readable privately, and was deleted; video ID:", video_id)
