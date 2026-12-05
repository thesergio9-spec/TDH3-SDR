#!/usr/bin/env python3
"""Live hardware test for TD-H3 Firmware v2.1 SDR binary protocol ('S')."""
import os
import select
import sys
import termios
import time

DEV = sys.argv[1] if len(sys.argv) > 1 else "/dev/ttyUSB0"


def open_serial_38400(dev: str) -> int:
    fd = os.open(dev, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK)
    attrs = termios.tcgetattr(fd)
    attrs[0] = 0
    attrs[1] = 0
    attrs[2] = termios.CS8 | termios.CREAD | termios.CLOCAL
    attrs[3] = 0
    attrs[4] = termios.B38400
    attrs[5] = termios.B38400
    attrs[6][termios.VMIN] = 0
    attrs[6][termios.VTIME] = 0
    termios.tcsetattr(fd, termios.TCSANOW, attrs)
    termios.tcflush(fd, termios.TCIOFLUSH)
    return fd


def xchg(fd: int, tx: bytes, expect: int, timeout: float = 1.5) -> bytes:
    termios.tcflush(fd, termios.TCIFLUSH)
    os.write(fd, tx)
    buf = bytearray()
    dl = time.monotonic() + timeout
    while len(buf) < expect and time.monotonic() < dl:
        if select.select([fd], [], [], 0.05)[0]:
            buf.extend(os.read(fd, 256))
    return bytes(buf)


def main() -> None:
    fd = open_serial_38400(DEV)
    try:
        r0 = xchg(fd, b"\x02", 8, timeout=0.8)
        print(f"0. Stock 0x02 ({len(r0)}B): {r0.hex(' ')}")

        r1 = xchg(fd, bytes([0x53, 0x01, 0, 0, 0, 0, 0]), 13)
        print(f"1. GET_STATUS ({len(r1)}B): {r1.hex(' ')}")
        if len(r1) == 13 and r1[0] == 0x53 and r1[1] == 0x01:
            f_hz = int.from_bytes(r1[2:6], "big") * 10
            rssi = int.from_bytes(r1[6:8], "big")
            noise = int.from_bytes(r1[8:10], "big")
            print(
                f"   -> Freq={f_hz/1e6:.5f} MHz, RSSI={rssi} ({(rssi&0x1FF)/2-160:.1f} dBm), "
                f"Noise={noise}, S={r1[10]}, Sys={r1[11]:#x}, Flags={r1[12]:#x}"
            )

        r2 = xchg(fd, bytes([0x53, 0x04, 0x30, 0, 0, 0, 0]), 4)
        print(f"2. READ_BK_REG 0x30 ({len(r2)}B): {r2.hex(' ')}")

        t0 = time.monotonic()
        r3 = xchg(fd, bytes([0x53, 0x06, 0x00, 0xDD, 0x41, 0x80, 0x04]), 3)
        r4 = xchg(fd, bytes([0x53, 0x07, 0x00, 0x09, 0xC4, 16, 0x00]), 3 + 32, timeout=2.5)
        dt = (time.monotonic() - t0) * 1000
        print(f"3. SWEEP 16 bins in {dt:.0f} ms: start={r3.hex(' ')} run_len={len(r4)}")
        if len(r4) == 35 and r4[0] == 0x53 and r4[1] == 0x07:
            dbms = [round(((int.from_bytes(r4[3 + i * 2 : 5 + i * 2], "big") & 0x1FF) / 2.0 - 160.0), 1) for i in range(16)]
            print("   -> dBm bins:", dbms)

        r5 = xchg(fd, bytes([0x53, 0x08, 0, 0, 0, 0, 0]), 3)
        print(f"4. RESTORE_RX ({len(r5)}B): {r5.hex(' ')}")
    finally:
        os.close(fd)


if __name__ == "__main__":
    main()
