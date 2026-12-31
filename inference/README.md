# 模块四推理服务

此服务只在受信网络中供 Java 后端调用，不对用户开放。`POST /ocr` 接收 JPEG 字节并返回 `lines:[{text,confidence,box}]`，其中 `box` 为归一化的 `[x,y,width,height]`。`POST /asr` 接收 16 kHz 单声道 WAV 并返回 `segments:[{startMs,endMs,text}]`，时间相对于当前音频片段；目前 FunASR 不提供可靠的句级置信度，因此不返回该字段。

使用独立 Python 环境安装 `requirements.txt` 后运行：

```powershell
python -m pip install -r inference/requirements.txt
python -m uvicorn inference.app:app --host 127.0.0.1 --port 8091
```

首次启动会下载 OCR、ASR、VAD 权重，体积较大。Windows CPU 环境下当前 PaddlePaddle 的 oneDNN 路径可能报 `ConvertPirAttribute2RuntimeAttribute`，服务已设置 `enable_mkldnn=False` 以保证可运行。Java 后端通过 `INFERENCE_URL` 指向该服务；推理服务未启动时，模块四记录覆盖失败，不会将视频误报为“无广告引流”。应先用少量标注视频核对 OCR、ASR 时间戳与推理速度，再调整长视频并发和抽帧间隔。
