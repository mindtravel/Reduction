"""Exercise the pet recording gesture on a disposable Android emulator with a synthetic microphone.

The debug build needs overlay/microphone permission, a fixture API key and wake-word listening off.
Start the AVD read-only, with audio hardware and localhost token-authenticated gRPC. Keep the
host microphone disabled. The check starts recording by holding the pet, cancels by sliding up
before release, and optionally releases without moving while the emulator has no external network.
"""
import argparse
import math
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import time

PACKAGE = "com.mindtravel.deepseekassistant.debug"
METHOD = "android.emulation.control.EmulatorController"


def varint(number):
    data = bytearray()
    while number >= 128:
        data.append(128 | (number & 127))
        number >>= 7
    data.append(number)
    return bytes(data)


def byte_field(number, data):
    return varint(number * 8 + 2) + varint(len(data)) + data


def tone(amplitude):
    # Mono, 16-bit PCM at 16 kHz. Default delivery uses backpressure so a slow guest
    # cannot lose queued tone samples to newer packets in the emulator's ring buffer.
    fmt = varint(8) + varint(16000) + varint(24) + varint(1)
    for i in range(150):
        level = amplitude if 15 <= i < 130 else 0
        samples = (round(level * math.sin(2 * math.pi * 625 * (i * 320 + j) / 16000))
                   for j in range(320))
        body = (byte_field(1, fmt) if i == 0 else b"") + byte_field(3, struct.pack("<320h", *samples))
        yield b"\x00" + struct.pack(">I", len(body)) + body


def controller(serial, port):
    pid_dir = Path(os.environ["XDG_RUNTIME_DIR"]) / "avd/running"
    for file in pid_dir.glob("pid_*.ini"):
        config = dict(row.split("=", 1) for row in file.read_text().splitlines() if "=" in row)
        if config.get("port.serial") == serial.removeprefix("emulator-") and config.get("grpc.port") == str(port):
            break
    else:
        raise AssertionError("No matching emulator discovery record")
    command = config.get("cmdline", "")
    assert "-read-only" in command and "-no-audio" not in command, "Use a read-only AVD with audio hardware"
    token = config["grpc.token"]
    assert re.fullmatch(r"[A-Za-z0-9_.+/=~-]+", token), "Unsupported emulator token format"

    def rpc(method, request):
        with tempfile.TemporaryDirectory() as folder:
            base = Path(folder)
            headers, result = base / "headers", base / "result"
            url = f"http://127.0.0.1:{port}/{METHOD}/{method}"
            command = ["curl", "--noproxy", "*", "-fsS", "--http2-prior-knowledge", "--max-time", "15",
                       "-H", "Content-Type: application/grpc", "-H", "te: trailers", "-D", str(headers), "-o", str(result)]
            # Keep the discovery token out of argv. Audio packets go through stdin.
            read_fd, write_fd = os.pipe()
            with os.fdopen(write_fd, "wb") as config:
                config.write(f'header = "Authorization: Bearer {token}"\n'.encode())
            with os.fdopen(read_fd, "rb") as config:
                command += ["--config", f"/dev/fd/{config.fileno()}", "--request", "POST", "--upload-file", "-", url]
                subprocess.run(command, input=request, timeout=18, check=True, pass_fds=(config.fileno(),))
            assert re.findall(r"(?im)^grpc-status:\s*(\d+)", headers.read_text()) == ["0"], "Emulator RPC failed"
            return result.read_bytes()
    return rpc


def until(probe, label, seconds=6):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = probe()
        if result:
            return result
        time.sleep(.15)
    raise AssertionError(label)


def check(adb, serial, port, check_send):
    assert re.fullmatch(r"emulator-\d+", serial)
    rpc = controller(serial, port)
    assert rpc("getMicrophoneState", bytes(5)) == bytes(5), "Host microphone must be disabled"

    def device(*args):
        return subprocess.check_output([adb, "-s", serial, *map(str, args)], text=True, timeout=15)

    assert device("shell", "getprop", "ro.kernel.qemu").strip() == "1"
    density = int(re.findall(r"(?:Physical|Override) density: (\d+)", device("shell", "wm", "density"))[-1]) / 160
    screen_width = int(re.findall(r"(\d+)x\d+", device("shell", "wm", "size"))[-1])
    pet_size, parked_width = 68, 68 * .38
    prompt_width, prompt_height = 300, 48

    def bounds(width_dp, height_dp):
        windows = device("shell", "dumpsys", "window", "windows")
        for window in re.split(r"(?m)^  Window #\d+", windows)[1:]:
            if not re.match(r" Window\{[^}]+u0 " + re.escape(PACKAGE) + r"\}:", window):
                continue
            match = re.search(r"Frames: [^\n]*? frame=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", window)
            if match:
                x, y, x2, y2 = map(int, match.groups())
                if abs(x2 - x - width_dp * density) < 3 and abs(y2 - y - height_dp * density) < 3:
                    return x, y, x2, y2
        return None

    def center(rect):
        return (rect[0] + rect[2]) // 2, (rect[1] + rect[3]) // 2

    def motion(action, position):
        device("shell", "cmd", "input", "motionevent", action, *position)

    def recording():
        return next((row for row in device("shell", "dumpsys", "audio").splitlines()
                     if row.lstrip().startswith("session:") and f"pack:{PACKAGE} " in row), "")

    def foreground():
        services = device("shell", "dumpsys", "activity", "services", PACKAGE + "/com.mindtravel.reduction.platform.android.ui.overlay.PetMicrophoneService")
        return "isForeground=true" in services

    def audio_log():
        return device("logcat", "-d", "-s", "ReductionAudio:D", "*:S")

    def stats():
        return re.findall(r"Microphone cancelled: samples=(\d+), peak=(\d+)", audio_log())

    def assert_idle(label):
        assert not recording() and not foreground() and not bounds(prompt_width, prompt_height), label

    def start_gesture():
        def settled():
            first = bounds(parked_width, pet_size)
            if first:
                time.sleep(.28)
                return first if bounds(parked_width, pet_size) == first else None
        parked = until(settled, "Pet overlay did not settle", seconds=10)
        x = (max(0, parked[0]) + min(screen_width, parked[2])) // 2
        y = (parked[1] + parked[3]) // 2
        motion("DOWN", (x, y))
        try:
            prompt = until(lambda: bounds(prompt_width, prompt_height), "Hold prompt did not appear")
            until(lambda: bounds(pet_size, pet_size), "Expanded pet is missing during recording")
        except BaseException:
            motion("CANCEL", (x, y))
            raise
        until(lambda: "silenced:false" in recording() and foreground(), "Android silenced the pet microphone")
        pet = until(lambda: bounds(pet_size, pet_size), "Expanded pet is missing during recording")
        assert prompt[3] <= pet[1] or prompt[1] >= pet[3], "The recording prompt overlaps the pet"
        return pet, prompt, (x, y)

    def check_recording_visuals(pet, notice):
        # Read only the disposable emulator's synthetic screen. Keep raw pixels in memory.
        image = subprocess.check_output([adb, "-s", serial, "exec-out", "screencap"], timeout=15)
        width, height, pixel_format = struct.unpack_from("<III", image)
        channels = {1: 4, 2: 4, 3: 3}.get(pixel_format)
        assert channels, f"Unexpected emulator capture format: {pixel_format}"
        offset = len(image) - width * height * channels
        assert offset in (12, 16), "Unexpected emulator capture header"

        def rgb(x, y):
            assert 0 <= x < width and 0 <= y < height, (x, y)
            index = offset + (y * width + x) * channels
            return image[index:index+3]

        cx, cy = center(pet)
        radius = min(pet[2] - pet[0], pet[3] - pet[1]) * .445
        halo = 0
        for i in range(40):
            angle = i * math.tau / 40
            red, green, blue = rgb(round(cx + math.cos(angle)*radius), round(cy + math.sin(angle)*radius))
            halo += green >= red + 14 and green >= blue + 8
        assert halo >= 24, f"Recording halo not visible at expected radius ({halo}/40 points)"
        x0, y0, x1, y1 = notice
        readable = 0
        for y in range(y0 + (y1-y0)//4, y1 - (y1-y0)//4, 2):
            for x in range(x0, x1, 2):
                readable += min(rgb(x, y)) > 200
        assert readable >= 15, "Recording prompt text is not visible"

    device("shell", "am", "start", "-W", "-n", PACKAGE + "/com.mindtravel.reduction.platform.android.ui.activity.MainActivity")
    device("shell", "input", "keyevent", "KEYCODE_HOME")
    takes = []
    try:
        for amplitude in (2400, 12000):
            previous = len(stats())
            pet, notice, origin = start_gesture()
            check_recording_visuals(pet, notice)
            assert rpc("injectAudio", b"".join(tone(amplitude))) == bytes(5)
            time.sleep(.25)
            motion("MOVE", (origin[0], round(origin[1] - 80*density)))
            motion("UP", (origin[0], round(origin[1] - 80*density)))
            until(lambda: not recording() and not foreground() and not bounds(prompt_width, prompt_height),
                  "Sliding up and releasing did not cancel and release the microphone")
            result = until(lambda: stats()[previous:], "No PCM capture diagnostic")
            samples, peak = map(int, result[-1])
            takes.append((amplitude, samples, peak))
            print(f"Tone {amplitude}: {samples} captured samples, peak {peak}. Up-slide cancelled and released the microphone.")
        if check_send:
            # Only exercise release-to-send in an offline fixture. ASR receives no external traffic.
            connectivity = device("shell", "dumpsys", "connectivity")
            assert re.search(r"(?im)^\s*Active default network:\s*(none|null)\s*$", connectivity), "Disable networking for the send check"
            previous = audio_log().count("Microphone stopped:")
            pet, _, origin = start_gesture()
            assert rpc("injectAudio", b"".join(tone(6000))) == bytes(5)
            motion("UP", origin)
            until(lambda: not recording() and not foreground() and not bounds(prompt_width, prompt_height),
                  "Releasing the hold did not stop the recording service and hide the prompt")
            until(lambda: audio_log().count("Microphone stopped:") > previous, "No stopped recording diagnostic")
            print("PASS releasing the hold sent the synthetic take and released microphone and foreground notification")
        assert all(samples >= 16000 and peak >= amplitude for amplitude, samples, peak in takes), takes
        assert takes[1][2] > takes[0][2] * 1.7, f"Captured amplitudes did not track the fixture: {takes}"
        print("PASS recording halo and prompt displayed; synthetic peaks matched")

    finally:
        if recording() or foreground():
            device("shell", "am", "force-stop", PACKAGE)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--grpc-port", type=int)
    parser.add_argument("--check-send-offline", action="store_true")
    args = parser.parse_args()
    if args.grpc_port is not None:
        check(args.adb, args.serial, args.grpc_port, args.check_send_offline)
    else:
        parser.error("--grpc-port is required for the audio check")
