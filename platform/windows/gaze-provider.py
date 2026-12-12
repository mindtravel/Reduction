"""Receive local WebView camera frames and return calibrated gaze coordinates."""

import base64
import binascii
import json
import math
import os
from pathlib import Path
import struct
import sys
import time


MAX_FRAME_BYTES = 12 * 1024 * 1024
MAX_COMMAND_BYTES = ((MAX_FRAME_BYTES + 2) // 3) * 4 + 1024
TARGETS = tuple((x, y) for y in (0.16, 0.5, 0.84) for x in (0.16, 0.5, 0.84))
SETTLE_SECONDS = 0.45
SAMPLES_PER_POINT = 8
FACE_TIMEOUT_SECONDS = 1.8


def send(kind, **values):
    print(json.dumps({"kind": kind, **values}, ensure_ascii=False), flush=True)


def receive_commands():
    # Read in the worker thread so Windows numerical-library loading does not compete with a blocked stdin reader.
    stream = sys.stdin.buffer
    while line := stream.readline(MAX_COMMAND_BYTES + 1):
        if len(line) > MAX_COMMAND_BYTES:
            while line and not line.endswith(b"\n"):
                line = stream.readline(MAX_COMMAND_BYTES + 1)
            yield {"kind": "frame"}
            continue
        try:
            command = json.loads(line)
        except (ValueError, UnicodeDecodeError):
            continue
        if isinstance(command, dict):
            yield command


def decode_frame(image, cv2, np):
    if not isinstance(image, str) or len(image) > (MAX_FRAME_BYTES * 4 + 2) // 3 + 2:
        return None
    try:
        data = base64.b64decode(image, validate=True)
        if len(data) < 33 or len(data) > MAX_FRAME_BYTES or not data.startswith(b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"):
            return None
        width, height = struct.unpack_from(">II", data, 16)
        if not (0 < width <= 8192 and 0 < height <= 8192 and width * height <= 4096 * 2160):
            return None
        return cv2.imdecode(np.frombuffer(data, dtype=np.uint8), cv2.IMREAD_COLOR)
    except (ValueError, binascii.Error, cv2.error):
        return None


class Calibration:
    def __init__(self, model, report, clock=time.monotonic):
        self.model = model
        self.report = report
        self.clock = clock
        self.trained = False
        self.index = None
        self.step = 0
        self.waiting_for_face = False

    def begin(self):
        self.index = 0
        self.features = []
        self.labels = []
        self.last_face_at = self.clock()
        self.waiting_for_face = False
        self.report("lost")
        self.next_target()

    def next_target(self):
        self.step = self.index + 1
        self.shown_at = None
        self.samples = 0
        x, y = TARGETS[self.index]
        self.report("calibration", x=x, y=y, step=self.step, total=len(TARGETS))

    def target_shown(self, step):
        if self.index is not None and type(step) is int and step == self.step and self.shown_at is None:
            self.shown_at = self.clock()

    def frame(self, features):
        if self.index is not None:
            self.sample(features)
            return
        point = self.model.predict(features) if self.trained and features is not None else None
        if point is not None:
            x, y = map(float, point)
            if math.isfinite(x) and math.isfinite(y) and 0 <= x < 1 and 0 <= y < 1:
                self.report("point", x=x, y=y, width=1, height=1)
                return
        self.report("lost")

    def sample(self, features):
        now = self.clock()
        if features is None:
            if not self.waiting_for_face and now - self.last_face_at >= FACE_TIMEOUT_SECONDS:
                self.waiting_for_face = True
                self.report("status", message="未检测到双眼。请正对摄像头，并让光线照到脸上。")
            return
        self.last_face_at = now
        if self.waiting_for_face:
            self.waiting_for_face = False
            self.report("status", message="已检测到双眼，请继续注视校准点。")
        if self.shown_at is None or now - self.shown_at < SETTLE_SECONDS:
            return
        self.features.append(features)
        self.labels.append(TARGETS[self.index])
        self.samples += 1
        if self.samples < SAMPLES_PER_POINT:
            return
        self.index += 1
        if self.index < len(TARGETS):
            self.next_target()
            return
        self.model.fit(self.features, self.labels)
        self.features.clear()
        self.labels.clear()
        self.index = None
        self.trained = True
        self.report("calibrated")


def face_model_path(check):
    override = os.environ.get("EYETRAX_FACE_LANDMARKER_MODEL")
    if override:
        return override
    model_path = Path(sys.prefix) / "face_landmarker.task"
    if check and not model_path.exists():
        from shutil import copyfileobj
        from urllib.request import urlopen

        temporary = model_path.with_suffix(".download")
        try:
            url = ("https://storage.googleapis.com/mediapipe-models/face_landmarker/"
                   "face_landmarker/float16/1/face_landmarker.task")
            with urlopen(url, timeout=30) as source, temporary.open("wb") as output:
                copyfileobj(source, output)
            temporary.replace(model_path)
        finally:
            temporary.unlink(missing_ok=True)
    return model_path if model_path.exists() else None


class EyeTraxModel:
    def __init__(self, np, check):
        from eyetrax import GazeEstimator

        self.np = np
        self.estimator = GazeEstimator(face_landmarker_model=face_model_path(check))

    def extract(self, frame):
        points, blink = self.estimator.extract_features(frame)
        return points if points is not None and not blink and self.np.isfinite(points).all() else None

    def fit(self, features, labels):
        self.estimator.train(self.np.asarray(features), self.np.asarray(labels))

    def predict(self, features):
        return self.estimator.predict([features])[0]

    def close(self):
        self.estimator.close()


class EyeGesturesModel:
    def __init__(self, np):
        from eyeGestures import EyeGestures_v3
        from sklearn.linear_model import Ridge

        self.np = np
        self.tracker = EyeGestures_v3()
        self.model = Ridge(alpha=0.5)

    def extract(self, frame):
        try:
            landmarks, blink, _ = self.tracker.getLandmarks(frame)
        except (AttributeError, IndexError, TypeError):
            # EyeGestures 3.2.4 indexes landmarks before checking for a detected face.
            face = getattr(self.tracker.face, "face", None)
            if not getattr(face, "multi_face_landmarks", None):
                return None
            raise
        return landmarks.ravel() if not blink and self.np.isfinite(landmarks).all() else None

    def fit(self, features, labels):
        self.model.fit(features, labels)

    def predict(self, features):
        return self.model.predict([features])[0]

    def close(self):
        self.tracker.finder.mp_face_mesh.close()


def run(model, read_frame):
    calibration = Calibration(model, send)
    send("ready")
    calibration.begin()
    for command in receive_commands():
        kind = command.get("kind")
        if kind == "target-shown":
            calibration.target_shown(command.get("step"))
        elif kind == "frame":
            try:
                frame = read_frame(command.get("image"))
                if frame is None:
                    raise ValueError("无法读取完整的无损摄像头画面")
                calibration.frame(model.extract(frame))
            finally:
                send("frame-ack")


def main():
    try:
        check = len(sys.argv) == 3 and sys.argv[1] == "--check"
        plugin = sys.argv[2] if check else sys.argv[1]
        with open(os.path.join(os.path.dirname(__file__), "gaze-native.json"), encoding="utf-8") as source:
            registration = json.load(source).get(plugin)
        if registration is None:
            raise ValueError("未知眼动插件。")
        import cv2
        import numpy as np

        factories = {"EyeTraxModel": lambda: EyeTraxModel(np, check), "EyeGesturesModel": lambda: EyeGesturesModel(np)}
        send("status", message="正在加载 " + registration["name"] + " 人脸模型。")
        model = factories[registration["factory"]]()
        try:
            if not check:
                run(model, lambda image: decode_frame(image, cv2, np))
        finally:
            model.close()
        return 0
    except ImportError as error:
        send("error", message=f"眼动依赖不可用，请重新运行安装脚本。{error}")
    except Exception as error:
        send("error", message=f"眼动插件无法继续：{error}")
    return 1


if __name__ == "__main__":
    sys.exit(main())
