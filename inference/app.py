"""Private OCR/ASR adapter for module four. Run on a trusted local network only."""

from __future__ import annotations

import os
import tempfile
from pathlib import Path

import cv2
import numpy as np
from fastapi import FastAPI, HTTPException, Request
from paddleocr import PaddleOCR
from funasr import AutoModel


app = FastAPI(title="VIDEOCHEAK inference")
ocr_model = PaddleOCR(
    enable_mkldnn=False,
    use_doc_orientation_classify=False,
    use_doc_unwarping=False,
    use_textline_orientation=False,
)
asr_model = AutoModel(
    model=os.getenv("ASR_MODEL", "paraformer-zh"),
    vad_model=os.getenv("ASR_VAD_MODEL", "fsmn-vad"),
    vad_kwargs={"max_single_segment_time": 30000},
    device=os.getenv("ASR_DEVICE", "cpu"),
    hub=os.getenv("ASR_HUB", "hf"),
    disable_update=True,
    trust_remote_code=False,
)


@app.post("/ocr")
async def ocr(request: Request) -> dict:
    body = await request.body()
    if not body or len(body) > 10_000_000:
        raise HTTPException(413, "invalid image")
    image = cv2.imdecode(np.frombuffer(body, dtype=np.uint8), cv2.IMREAD_COLOR)
    if image is None:
        raise HTTPException(422, "invalid image")
    height, width = image.shape[:2]
    result = ocr_model.predict(image)[0].json["res"]
    lines = []
    texts = result.get("rec_texts", [])
    scores = result.get("rec_scores", [])
    boxes = result.get("rec_boxes", [])
    for text, score, box in zip(texts, scores, boxes):
        x1, y1, x2, y2 = [float(value) for value in box]
        lines.append({
            "text": text,
            "confidence": float(score),
            "box": [x1 / width, y1 / height,
                    (x2 - x1) / width, (y2 - y1) / height],
        })
    return {"lines": lines}


@app.post("/asr")
async def asr(request: Request) -> dict:
    body = await request.body()
    if not body or len(body) > 5_000_000:
        raise HTTPException(413, "invalid audio")
    with tempfile.TemporaryDirectory(prefix="videocheak-asr-") as directory:
        audio = Path(directory) / "chunk.wav"
        audio.write_bytes(body)
        results = asr_model.generate(
            input=str(audio), batch_size_s=60,
            batch_size_threshold_s=30, sentence_timestamp=True,
        )
    if not results:
        return {"segments": []}
    result = results[0]
    segments = []
    for item in result.get("sentence_info", []):
        segments.append({
            "startMs": int(item["start"]),
            "endMs": int(item["end"]),
            "text": item.get("text", item.get("sentence", "")),
        })
    if not segments and result.get("text"):
        raise HTTPException(503, "ASR did not provide sentence timestamps")
    return {"segments": segments}
