"""Small local HTTP check for the OCR and ASR adapter."""

import io
import json
import wave

import requests
from PIL import Image, ImageDraw, ImageFont


base = "http://127.0.0.1:8091"
text = "\u52a0V\u9886\u53d6\u798f\u5229 \u5fae\u4fe1\u53f7 abc123"
image = Image.new("RGB", (900, 180), "white")
font = ImageFont.truetype("C:/Windows/Fonts/msyh.ttc", 48)
ImageDraw.Draw(image).text((25, 40), text, fill="black", font=font)
image_bytes = io.BytesIO()
image.save(image_bytes, format="JPEG")
ocr = requests.post(base + "/ocr", data=image_bytes.getvalue(), timeout=120)
ocr.raise_for_status()
print("OCR:", json.dumps(ocr.json(), ensure_ascii=True))

audio_bytes = io.BytesIO()
with wave.open(audio_bytes, "wb") as audio:
    audio.setnchannels(1)
    audio.setsampwidth(2)
    audio.setframerate(16000)
    audio.writeframes(b"\x00\x00" * 32000)
asr = requests.post(base + "/asr", data=audio_bytes.getvalue(), timeout=120)
asr.raise_for_status()
print("ASR silence:", json.dumps(asr.json(), ensure_ascii=True))
