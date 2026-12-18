"""Run by VideoCostTest inside the app's packaged Python: what a video call's media costs in CPU time.

Nothing here touches the network. The media is built and protected before the clock starts, and then goes through
upstream's own receive path, from the datagram to the 24 kHz audio and the H.264 access units. Not in the numbers:
the event loop and its sockets, the handover to Kotlin, the playback and the video decoder.
"""
import asyncio
import json
import math
import os
import platform
import random
import struct
import time

from androidtv import natives  # noqa: F401  first, so that upstream's rtc finds the app's libopus
from musegadget.rtc.join import JoinAnswer, JoinOffer
from musegadget.rtc.media import (H264_PT, OPUS_PT, SERVER_AUDIO_SSRC, SERVER_VIDEO_SSRC, MediaSession, _Path)
from musegadget.rtc.opus import OpusEncoder
from musegadget.rtc.rtp import build_rtp
from musegadget.rtc.srtp import SrtpSession
from musegadget.video_call import VideoCall

AUDIO_PER_S = 50          # Opus packets of 20 ms
MICROPHONE_PER_S = 25     # frames of 40 ms, as the app hands them over
FRAMES_PER_S = 30
UNIT_BYTES = 1_000_000 // 8 // FRAMES_PER_S     # about 1 Mbit/s, as upstream describes Muse's video
PACKET_BYTES = 1200
START_CODE = b"\0\0\0\1"
SPS = bytes.fromhex("6742c0298c648701848078442324")   # 448x768, from upstream's tests
PPS = bytes.fromhex("68ce3c80")


class Screen:
    """A video output that only counts."""

    needs_keyframe = False

    def __init__(self):
        self.units = self.bytes = 0

    def write_unit(self, unit):
        self.units += 1
        self.bytes += len(unit)


def voice(rate, pieces):
    """One second of a voice-like sound (a hum with overtones that rises and falls, and some noise), cut in pieces."""
    noise = random.Random(1)
    out = []
    for i in range(rate):
        t = i / rate
        loud = 3000 * (1 + math.sin(2 * math.pi * 3 * t))
        tone = sum(math.sin(2 * math.pi * 140 * k * t) / k for k in (1, 2, 3, 5, 8))
        out.append(int(loud * tone / 2 + noise.uniform(-300, 300)))
    pcm, size = struct.pack(f"<{rate}h", *out), rate * 2 // pieces
    return [pcm[at:at + size] for at in range(0, len(pcm), size)]


def fragments(nal):
    """One NAL unit as FU-A payloads (RFC 6184, 5.8)."""
    size = PACKET_BYTES - 2
    parts = [nal[i:i + size] for i in range(1, len(nal), size)]
    last = len(parts) - 1
    return [bytes([nal[0] & 0xE0 | 28, (at == 0) << 7 | (at == last) << 6 | nal[0] & 0x1F]) + part
            for at, part in enumerate(parts)]


def access_unit(number):
    """The NAL units of one frame: a keyframe with its parameter sets every second, and as large as the others."""
    key = number % FRAMES_PER_S == 0
    # No zero bytes: a synthetic payload must not look like a start code.
    slice_ = bytes([0x65 if key else 0x41]) + os.urandom(UNIT_BYTES - 1).replace(b"\0", b"\1")
    return [SPS, PPS, slice_] if key else [slice_]


class Media:
    """What Muse would send in ``seconds``, as protected datagrams grouped by second, and what the device sends."""

    def __init__(self, seconds):
        self.seconds = seconds
        key = os.urandom(30)   # the call's SRTP key, which travels in its JOIN
        self.offer = JoinOffer(b"", "client", "server", "client-password", "server-password", key, "1", 1)
        protect = SrtpSession(key).protect_rtp
        encoder = OpusEncoder()
        sound = voice(48000, AUDIO_PER_S)
        try:
            self.audio = [[protect(build_rtp(OPUS_PT, number, number * 960, SERVER_AUDIO_SSRC,
                                             encoder.encode(sound[number % AUDIO_PER_S])))
                           for number in range(second * AUDIO_PER_S, (second + 1) * AUDIO_PER_S)]
                          for second in range(seconds)]
        finally:
            encoder.close()
        self.video, self.units = [], []
        seq = 0
        for second in range(seconds):
            packets = []
            for number in range(second * FRAMES_PER_S, (second + 1) * FRAMES_PER_S):
                nals = access_unit(number)
                self.units.append(b"".join(START_CODE + nal for nal in nals))
                payloads = [part for nal in nals for part in (fragments(nal) if len(nal) > PACKET_BYTES else [nal])]
                for at, payload in enumerate(payloads):
                    packets.append(protect(build_rtp(H264_PT, seq, number * 3000, SERVER_VIDEO_SSRC, payload,
                                                     marker=at == len(payloads) - 1)))
                    seq += 1
            self.video.append(packets)
        self.both = [spread(audio, video) for audio, video in zip(self.audio, self.video)]
        self.microphone = [voice(24000, MICROPHONE_PER_S)] * seconds


def spread(audio, video):
    """One second of both streams in the order in which they would arrive."""
    timed = [(at / len(audio), packet) for at, packet in enumerate(audio)]
    timed += [(at / len(video), packet) for at, packet in enumerate(video)]
    return [packet for _, packet in sorted(timed, key=lambda item: item[0])]


def total(groups):
    """Packets in all seconds, or bytes in all units."""
    return sum(map(len, groups))


def new_call(media, screen):
    """A VideoCall with its media session, connected to nothing."""
    call = VideoCall(None, device_id="cost", video_output=screen)
    call.media = MediaSession(media.offer, JoinAnswer("server", 200, "", ""), "", 0,
                              on_audio=call._audio, on_video=call._video)
    path = _Path("udp4", call.media)
    call.media._selected = path
    return call, path


async def receive(media, audio, video):
    """CPU seconds for one pass; raises unless everything that was built was accepted."""
    screen = Screen()
    call, path = new_call(media, screen)
    played, spent = 0, 0.0
    try:
        for packets in (media.both if audio and video else media.audio if audio else media.video):
            began = time.thread_time()
            for packet in packets:
                call.media._receive(path, packet)
            spent += time.thread_time() - began
            played += call._playback_bytes   # the call's player takes it from here
            call._playback.clear()
            call._playback_bytes = 0
        stats = call.media.stats
        seen = (stats.srtp_errors, stats.decode_errors, stats.late_audio, call.playback_dropped, stats.rtp_audio,
                stats.rtp_video, played, screen.units, screen.bytes)
        wanted = (0, 0, 0, 0, total(media.audio) if audio else 0, total(media.video) if video else 0,
                  media.seconds * 48000 if audio else 0, len(media.units) if video else 0,
                  total(media.units) if video else 0)
        assert seen == wanted, (
            f"(srtp errors, decode errors, late, dropped, audio packets, video packets, audio bytes, units, unit bytes) "
            f"are {seen} and not {wanted}")
    finally:
        await call.media.close()
    return spent


class Spoken(Exception):
    """The microphone has nothing more."""


async def send(media):
    """CPU seconds for the microphone's way out: the call's own input loop, which does not wait for a source like this."""
    call, path = new_call(media, Screen())
    sent = []
    path.send = sent.append

    async def microphone():
        for frames in media.microphone:
            for frame in frames:
                yield frame
        raise Spoken   # else the loop would go on with silence, in real time

    try:
        began = time.thread_time()
        try:
            await call._input(microphone(), True)
        except Spoken:
            pass
        spent = time.thread_time() - began
        assert len(sent) == media.seconds * AUDIO_PER_S, f"{len(sent)} packets sent and not {media.seconds * AUDIO_PER_S}"
    finally:
        await call.media.close()
    return spent


async def _measure(seconds, rounds):
    began = time.monotonic()
    media = Media(seconds)
    built = time.monotonic() - began
    results = []
    for _ in range(rounds):
        began, cpu = time.monotonic(), time.thread_time()
        spent = {"audio": await receive(media, True, False), "video": await receive(media, False, True),
                 "both": await receive(media, True, True), "send": await send(media)}
        result = {name: round(value * 1000 / seconds, 2) for name, value in spent.items()}
        # Well below 1: something else was running, and the numbers are less certain.
        result["cpu_share"] = round((time.thread_time() - cpu) / (time.monotonic() - began), 2)
        results.append(result)
    return {"python": platform.python_version(), "audio_packets": total(media.audio), "video_packets": total(media.video), "units": len(media.units),
            "video_kbit_per_s": round(total(media.units) * 8 / seconds / 1000),
            "build_s": round(built, 1), "rounds": results}


def measure(seconds, rounds):
    """JSON: the sizes of what was built and, for each round, CPU milliseconds per second of media."""
    return json.dumps(asyncio.run(_measure(seconds, rounds)))
