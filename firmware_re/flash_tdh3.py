#!/usr/bin/env python3
"""Linux serial IAP flasher for TIDRADIO TD-H3 (no external dependencies)."""
import argparse
import os
import select
import sys
import termios
import time
from pathlib import Path

INIT_SEQUENCE = bytes([0xA0, 0xEE, 0x74, 0x71, 0x07, 0x74] + [0x55] * 30)


def open_serial_115200(dev: str) -> int:
    fd = os.open(dev, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK)
    attrs = termios.tcgetattr(fd)
    # Raw 115200 8N1
    attrs[0] = 0  # iflag
    attrs[1] = 0  # oflag
    attrs[2] = termios.CS8 | termios.CREAD | termios.CLOCAL  # cflag
    attrs[3] = 0  # lflag
    attrs[4] = termios.B115200
    attrs[5] = termios.B115200
    attrs[6][termios.VMIN] = 0
    attrs[6][termios.VTIME] = 0
    termios.tcsetattr(fd, termios.TCSANOW, attrs)
    termios.tcflush(fd, termios.TCIOFLUSH)
    return fd


def write_all(fd: int, data: bytes) -> None:
    view = memoryview(data)
    sent = 0
    while sent < len(data):
        _, writable, _ = select.select([], [fd], [], 2.0)
        if not writable:
            raise TimeoutError("Serial write timeout")
        sent += os.write(fd, view[sent:])


def read_byte(fd: int, timeout_s: float) -> int | None:
    readable, _, _ = select.select([fd], [], [], timeout_s)
    if not readable:
        return None
    b = os.read(fd, 1)
    return b[0] if b else None


def flash_firmware(dev: str, bin_path: Path) -> None:
    raw = bin_path.read_bytes()
    rem = len(raw) % 32
    if rem:
        raw += b"\xFF" * (32 - rem)
    if len(raw) > 0xF800:
        raise SystemExit(f"Firmware too large: {len(raw):#x} > 0xF800")

    last_block = (len(raw) // 32) - 1
    print(f"Loaded {bin_path} ({len(raw)} bytes, {last_block + 1} blocks)")

    fd = open_serial_115200(dev)
    try:
        print(f"Listening on {dev} @ 115200 baud...")
        print(">> Turn OFF the radio, hold PTT, and turn ON the radio <<")
        sys.stdout.flush()

        detected = False
        last_a5_time = 0.0

        # Phase 1: Wait for 0xA5 handshake bytes from bootloader
        while True:
            b = read_byte(fd, 0.1)
            now = time.monotonic()
            if b is not None:
                if b == 0xA5:
                    if not detected:
                        detected = True
                        print("Bootloader detected (0xA5)! Sending init sequence...")
                        sys.stdout.flush()
                        write_all(fd, INIT_SEQUENCE)
                    last_a5_time = now
                elif detected:
                    raise RuntimeError(f"Unexpected byte during handshake: {b:#04x}")
            elif detected and (now - last_a5_time) >= 0.45:
                break

        # Phase 2: Send 32-byte blocks and wait for 0xA3 ACK
        print("Flashing blocks...")
        for block in range(last_block + 1):
            pkt = bytearray(36)
            pkt[0] = 0xA2 if block == last_block else 0xA1
            pkt[1] = (block >> 8) & 0xFF
            pkt[2] = block & 0xFF
            chunk = raw[block * 32 : (block + 1) * 32]
            pkt[4:36] = chunk
            pkt[3] = sum(chunk) & 0xFF

            write_all(fd, bytes(pkt))

            ack = read_byte(fd, 3.0)
            if ack != 0xA3:
                raise RuntimeError(f"Block {block}/{last_block} failed: expected 0xA3, got {ack!r}")

            if block % 50 == 0 or block == last_block:
                pct = ((block + 1) * 100) // (last_block + 1)
                print(f"  Block {block}/{last_block} ({pct}%)")
                sys.stdout.flush()

        print("Flashing complete! You can release PTT and power-cycle the radio.")
    finally:
        os.close(fd)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--port", default="/dev/ttyUSB0")
    p.add_argument("--bin", type=Path, default=Path("/home/sergio/tdh3_re/H3_250317_SDR.BIN"))
    args = p.parse_args()
    flash_firmware(args.port, args.bin)
