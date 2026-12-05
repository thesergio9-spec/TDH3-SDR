#!/usr/bin/env python3
"""Patcher v2.1 for TIDRADIO TD-H3 H3_250317.BIN.

Features:
- Hooks BOTH UART1 (wired USB-C / K-port: 0xD4DC/0xD718/0xC54C/0xEBC0) AND UART0 (BT: 0xCFF2/0xDD00/0xC13F/0xF035)
- Hardware TX-active guard (bit 0x33 | bit 0x92 | bit 0xB1) on all RF commands
- Factory RX PLL retune sequence (Reg 0x37=0x1F0F, Reg 0x30=0x0000, Reg 0x39/0x38, Reg 0x30=0xBFF1)
- Firmware-level WRITE_BK_REG guard blocking Reg 0x36 and TX/PA bits (0x400E) on Reg 0x30
- Accurate RX frequency in GET_STATUS (XDATA 0x0309..0x030C) + live TX/RX status flags (13 bytes)
- Fast batch sweep commands (0x06 SWEEP_SET_START + 0x07 SWEEP_RUN)
- Clean factory VFO RX restore command (0x08 RESTORE_RX -> LCALL 0x849A)
- RX lower-bound unlock 108 MHz -> 18 MHz (RX only; TX limits untouched)
"""
import argparse
from pathlib import Path

EXPECTED_SIZE = 0xF0E7
CODE_CAVE_START = 0xF100
BOOTLOADER_LIMIT = 0xF580  # bootloader starts at 0xF800

HOOKS = {
    # UART0 (Bluetooth / secondary)
    0xD014: bytes.fromhex("90047FE064506006"),
    0xDD24: bytes.fromhex("7016751B0722"),
    0xD035: bytes.fromhex("12C13F"),
    # UART1 (Wired USB-C / K-port)
    0xD73C: bytes.fromhex("701675160722"),
    0xD515: bytes.fromhex("12C54C"),
}

RX_108_LOCS = (0x2A46, 0x2ACC, 0x2B09)
ORIG_108_MHZ = bytes.fromhex("7F807ECB7DA47C00")  # 108.00000 MHz (10 Hz units)
NEW_18_MHZ = bytes.fromhex("7F407E777D1B7C00")    # 18.00000 MHz (10 Hz units)

# Scratch RAM inside unused upper section of 37-byte UART buffer (0x047F..0x04A3)
SCRATCH_FREQ = 0x0490    # 4 bytes big-endian (10 Hz units)
SCRATCH_DELAY = 0x0494   # 1 byte settle loops
SCRATCH_STEP = 0x0495    # 3 bytes big-endian (10 Hz units)
SCRATCH_COUNT = 0x0498   # 1 byte remaining bins
SCRATCH_UART = 0x0499    # 0 = UART1 (0xEBC0 wired), 1 = UART0 (0xF035 BT)
SCRATCH_SAVED_SQL = 0x049A  # saved squelch level for audio monitor toggle


class Asm8051:
    """Two-pass symbolic 8051 assembler for small code-cave patches."""

    def __init__(self, org: int):
        self.org = org
        self.ops = []
        self.labels: dict[str, int] = {}

    def label(self, name: str):
        self.ops.append(("LABEL", name))

    def emit(self, *bs: int):
        self.ops.append(("BYTES", bytes(bs)))

    def ljmp(self, target):
        self.ops.append(("ADDR16", 0x02, target))

    def lcall(self, target):
        self.ops.append(("ADDR16", 0x12, target))

    def sjmp(self, target: str):
        self.ops.append(("REL8", 0x80, target))

    def jz(self, target: str):
        self.ops.append(("REL8", 0x60, target))

    def jnz(self, target: str):
        self.ops.append(("REL8", 0x70, target))

    def jc(self, target: str):
        self.ops.append(("REL8", 0x40, target))

    def jnc(self, target: str):
        self.ops.append(("REL8", 0x50, target))

    def djnz_r(self, reg: int, target: str):
        self.ops.append(("REL8", 0xD8 + reg, target))

    def jb(self, bit: int, target: str):
        self.ops.append(("BITREL", 0x20, bit, target))

    def jnb(self, bit: int, target: str):
        self.ops.append(("BITREL", 0x30, bit, target))

    def cjne_a_imm(self, imm: int, target: str):
        self.ops.append(("CJNE", 0xB4, imm, target))

    def mov_dptr(self, addr: int):
        self.emit(0x90, (addr >> 8) & 0xFF, addr & 0xFF)

    def _size(self, op) -> int:
        kind = op[0]
        if kind == "LABEL":
            return 0
        if kind == "BYTES":
            return len(op[1])
        if kind in ("ADDR16", "CJNE", "BITREL"):
            return 3
        if kind == "REL8":
            return 2
        raise ValueError(f"Unknown op: {kind}")

    def assemble(self) -> tuple[bytes, dict[str, int]]:
        pc = self.org
        self.labels.clear()
        for op in self.ops:
            if op[0] == "LABEL":
                if op[1] in self.labels:
                    raise ValueError(f"Duplicate label: {op[1]}")
                self.labels[op[1]] = pc
            else:
                pc += self._size(op)

        out = bytearray()
        pc = self.org
        for op in self.ops:
            kind = op[0]
            if kind == "LABEL":
                continue
            elif kind == "BYTES":
                out.extend(op[1])
                pc += len(op[1])
            elif kind == "ADDR16":
                opcode, tgt = op[1], op[2]
                addr = self.labels[tgt] if isinstance(tgt, str) else tgt
                out.extend((opcode, (addr >> 8) & 0xFF, addr & 0xFF))
                pc += 3
            elif kind == "REL8":
                opcode, tgt = op[1], op[2]
                addr = self.labels[tgt]
                rel = addr - (pc + 2)
                if not (-128 <= rel <= 127):
                    raise ValueError(f"REL8 out of range for {tgt}: {rel}")
                out.extend((opcode, rel & 0xFF))
                pc += 2
            elif kind in ("CJNE", "BITREL"):
                opcode, arg, tgt = op[1], op[2], op[3]
                addr = self.labels[tgt]
                rel = addr - (pc + 3)
                if not (-128 <= rel <= 127):
                    raise ValueError(f"{kind} out of range for {tgt}: {rel}")
                out.extend((opcode, arg & 0xFF, rel & 0xFF))
                pc += 3
        return bytes(out), dict(self.labels)


def build_code_cave() -> tuple[bytes, dict[str, int]]:
    a = Asm8051(CODE_CAVE_START)

    # --- UART0 hooks (Bluetooth) ---
    a.label("hook_u0_magic")
    a.mov_dptr(0x047F)
    a.emit(0xE0)
    a.cjne_a_imm(0x50, "u0_chk_s")
    a.ljmp(0xD022)
    a.label("u0_chk_s")
    a.cjne_a_imm(0x53, "u0_bad")
    a.ljmp(0xD022)
    a.label("u0_bad")
    a.ljmp(0xD01C)

    a.label("hook_u0_pkt_len")
    a.jz("u0_len_7")
    a.cjne_a_imm(0x03, "u0_len_bad")
    a.label("u0_len_7")
    a.emit(0x75, 0x1B, 0x07, 0x22)  # MOV 0x1B,#7; RET
    a.label("u0_len_bad")
    a.ljmp(0xDD3C)

    a.label("hook_u0_dispatch")
    a.mov_dptr(0x047F)
    a.emit(0xE0)
    a.cjne_a_imm(0x53, "u0_orig")
    a.mov_dptr(SCRATCH_UART)
    a.emit(0x74, 0x01, 0xF0)        # SCRATCH_UART = 1 (UART0)
    a.sjmp("sdr_dispatch_common")
    a.label("u0_orig")
    a.ljmp(0xC13F)

    # --- UART1 hooks (Wired USB-C / K-port) ---
    a.label("hook_u1_pkt_len")
    a.jz("u1_len_7")
    a.cjne_a_imm(0x03, "u1_len_bad")
    a.label("u1_len_7")
    a.emit(0x75, 0x16, 0x07, 0x22)  # MOV 0x16,#7; RET
    a.label("u1_len_bad")
    a.ljmp(0xD754)

    a.label("hook_u1_dispatch")
    a.mov_dptr(0x047F)
    a.emit(0xE0)
    a.cjne_a_imm(0x53, "u1_orig")
    a.mov_dptr(SCRATCH_UART)
    a.emit(0xE4, 0xF0)              # SCRATCH_UART = 0 (UART1)
    a.sjmp("sdr_dispatch_common")
    a.label("u1_orig")
    a.ljmp(0xC54C)

    # --- Common SDR Command Dispatcher ---
    a.label("sdr_dispatch_common")
    a.mov_dptr(0x047F)
    a.emit(0xE4, 0xF0)              # Clear magic byte so prog dispatcher ignores it
    a.mov_dptr(0x0480)
    a.emit(0xE0)                    # cmd = XDATA[0x0480]
    a.cjne_a_imm(0x01, "chk_02")
    a.ljmp("cmd_get_status")
    a.label("chk_02")
    a.cjne_a_imm(0x02, "chk_03")
    a.ljmp("cmd_tune_rssi")
    a.label("chk_03")
    a.cjne_a_imm(0x03, "chk_04")
    a.ljmp("cmd_set_mod")
    a.label("chk_04")
    a.cjne_a_imm(0x04, "chk_05")
    a.ljmp("cmd_read_reg")
    a.label("chk_05")
    a.cjne_a_imm(0x05, "chk_06")
    a.ljmp("cmd_write_reg")
    a.label("chk_06")
    a.cjne_a_imm(0x06, "chk_07")
    a.ljmp("cmd_sweep_start")
    a.label("chk_07")
    a.cjne_a_imm(0x07, "chk_08")
    a.ljmp("cmd_sweep_run")
    a.label("chk_08")
    a.cjne_a_imm(0x08, "chk_09")
    a.ljmp("cmd_restore_rx")
    a.label("chk_09")
    a.cjne_a_imm(0x09, "chk_0a")
    a.ljmp("cmd_set_vfo_freq")
    a.label("chk_0a")
    a.cjne_a_imm(0x0A, "cmd_ret")
    a.ljmp("cmd_set_monitor")
    a.label("cmd_ret")
    a.emit(0x22)                    # RET

    # Helper: uart_send(R7) -> routes to UART1 (0xEBC0) or UART0 (0xF035) preserving DPTR
    a.label("uart_send")
    a.emit(0xC0, 0x82, 0xC0, 0x83)  # PUSH DPL; PUSH DPH
    a.mov_dptr(SCRATCH_UART)
    a.emit(0xE0)
    a.emit(0xD0, 0x83, 0xD0, 0x82)  # POP DPH; POP DPL
    a.jnz("use_uart0")
    a.ljmp(0xEBC0)                  # UART1_SendByte (wired USB-C / K-port)
    a.label("use_uart0")
    a.ljmp(0xF035)                  # UART0_SendByte (Bluetooth)

    # Helper: is_tx_active -> Carry=1 if TX_ACTIVE (0x33) or PA pins (0x92, 0xB1) active
    a.label("is_tx_active")
    a.jb(0x33, "tx_yes")
    a.jb(0x92, "tx_yes")
    a.jb(0xB1, "tx_yes")
    a.emit(0xC3, 0x22)              # CLR C; RET
    a.label("tx_yes")
    a.emit(0xD3, 0x22)              # SETB C; RET

    # Helper: send_err(R7=rejected_cmd) -> sends 53 EE <cmd>
    a.label("send_err")
    a.emit(0xC0, 0x07)
    a.emit(0x7F, 0xEE)
    a.lcall("send_hdr")
    a.emit(0xD0, 0x07)
    a.ljmp("uart_send")

    # Helper: send_hdr(R7=cmd) -> sends 0x53, R7
    a.label("send_hdr")
    a.emit(0xC0, 0x07)
    a.emit(0x7F, 0x53)
    a.lcall("uart_send")
    a.emit(0xD0, 0x07)
    a.ljmp("uart_send")

    # Helper: send_xdata_pair(DPTR) -> sends @DPTR, @(DPTR+1)
    a.label("send_xdata_pair")
    a.emit(0xE0, 0xFF)
    a.emit(0xC0, 0x82, 0xC0, 0x83)
    a.lcall("uart_send")
    a.emit(0xD0, 0x83, 0xD0, 0x82)
    a.emit(0xA3, 0xE0, 0xFF)
    a.ljmp("uart_send")

    # Helper: copy_arg5_to_scratch -> copies XDATA[0x0481..0x0485] to SCRATCH_FREQ..SCRATCH_DELAY
    a.label("copy_arg5_to_scratch")
    a.emit(0x7E, 0x05, 0x7D, 0x00)
    a.label("copy5_loop")
    a.emit(0x74, 0x81, 0x2D, 0xF5, 0x82, 0x75, 0x83, 0x04)
    a.emit(0xE0, 0xFC)
    a.emit(0x74, SCRATCH_FREQ & 0xFF, 0x2D, 0xF5, 0x82)
    a.emit(0xEC, 0xF0, 0x0D)
    a.djnz_r(6, "copy5_loop")
    a.emit(0x22)

    # Helper: bk_tune_rx_pll -> tunes RX-only using SCRATCH_FREQ[4] + SCRATCH_DELAY, reads Reg 0x67
    a.label("bk_tune_rx_pll")
    a.emit(0xC2, 0xAF)              # CLR EA
    a.emit(0x7B, 0x0F, 0x7D, 0x1F, 0x7F, 0x37)
    a.lcall(0xE74F)
    a.emit(0x7B, 0x00, 0x7D, 0x00, 0x7F, 0x30)
    a.lcall(0xE74F)
    a.mov_dptr(SCRATCH_FREQ)
    a.emit(0xE0, 0xFD, 0xA3, 0xE0, 0xFB, 0x7F, 0x39)
    a.lcall(0xE74F)
    a.mov_dptr(SCRATCH_FREQ + 2)
    a.emit(0xE0, 0xFD, 0xA3, 0xE0, 0xFB, 0x7F, 0x38)
    a.lcall(0xE74F)
    a.emit(0x7B, 0xF1, 0x7D, 0xBF, 0x7F, 0x30)
    a.lcall(0xE74F)
    a.emit(0xD2, 0xAF)              # SETB EA
    a.mov_dptr(SCRATCH_DELAY)
    a.emit(0xE0)
    a.jz("pll_read_rssi")
    a.emit(0xFE)
    a.label("pll_outer")
    a.emit(0x7C, 0xFF)
    a.label("pll_inner")
    a.djnz_r(4, "pll_inner")
    a.emit(0xC0, 0x06)
    a.lcall(0xF040)                 # WDT_Kick
    a.emit(0xD0, 0x06)
    a.djnz_r(6, "pll_outer")
    a.label("pll_read_rssi")
    a.emit(0xC2, 0xAF)
    a.emit(0x7F, 0x67)
    a.lcall(0xC8FC)
    a.emit(0xD2, 0xAF, 0x22)

    # CMD 0x01: GET_STATUS (13 bytes)
    a.label("cmd_get_status")
    a.emit(0x7F, 0x01)
    a.lcall("send_hdr")
    a.mov_dptr(0x0309)
    a.lcall("send_xdata_pair")
    a.mov_dptr(0x030B)
    a.lcall("send_xdata_pair")
    a.emit(0x7F, 0x67)
    a.lcall(0xC8FC)
    a.mov_dptr(0x02F6)
    a.lcall("send_xdata_pair")
    a.emit(0x7F, 0x64)
    a.lcall(0xC8FC)
    a.mov_dptr(0x02F6)
    a.lcall("send_xdata_pair")
    a.mov_dptr(0x02BF)
    a.emit(0xE0, 0xFF)
    a.lcall("uart_send")
    a.mov_dptr(0x0143)
    a.emit(0xE0, 0xFF)
    a.lcall("uart_send")
    a.emit(0xE4)
    a.lcall("is_tx_active")
    a.jnc("st_no_tx")
    a.emit(0x44, 0x01)
    a.label("st_no_tx")
    a.jnb(0x27, "st_no_rx")
    a.emit(0x44, 0x02)
    a.label("st_no_rx")
    a.emit(0xFF)
    a.ljmp("uart_send")

    # CMD 0x02: TUNE_AND_RSSI
    a.label("cmd_tune_rssi")
    a.lcall("is_tx_active")
    a.jnc("tune_ok")
    a.emit(0x7F, 0x02)
    a.ljmp("send_err")
    a.label("tune_ok")
    a.lcall("copy_arg5_to_scratch")
    a.lcall("bk_tune_rx_pll")
    a.emit(0x7F, 0x02)
    a.lcall("send_hdr")
    a.mov_dptr(0x02F6)
    a.ljmp("send_xdata_pair")

    # CMD 0x03: SET_MOD
    a.label("cmd_set_mod")
    a.lcall("is_tx_active")
    a.jnc("mod_ok")
    a.emit(0x7F, 0x03)
    a.ljmp("send_err")
    a.label("mod_ok")
    a.mov_dptr(0x0481)
    a.emit(0xE0, 0xFF, 0x7E, 0x00, 0xC0, 0x07)
    a.lcall(0xD432)
    a.emit(0x7F, 0x03)
    a.lcall("send_hdr")
    a.emit(0xD0, 0x07)
    a.ljmp("uart_send")

    # CMD 0x04: READ_BK_REG
    a.label("cmd_read_reg")
    a.mov_dptr(0x0481)
    a.emit(0xE0, 0xFF)
    a.lcall(0xC8FC)
    a.emit(0x7F, 0x04)
    a.lcall("send_hdr")
    a.mov_dptr(0x02F6)
    a.ljmp("send_xdata_pair")

    # CMD 0x05: WRITE_BK_REG (blocks TX active, Reg 0x36, and TX/PA mask 0x400E on Reg 0x30)
    a.label("cmd_write_reg")
    a.lcall("is_tx_active")
    a.jc("wreg_reject")
    a.mov_dptr(0x0481)
    a.emit(0xE0)
    a.cjne_a_imm(0x36, "wreg_chk30")
    a.sjmp("wreg_reject")
    a.label("wreg_chk30")
    a.cjne_a_imm(0x30, "wreg_exec")
    a.mov_dptr(0x0482)
    a.emit(0xE0, 0x54, 0x40)
    a.jnz("wreg_reject")
    a.emit(0xA3, 0xE0, 0x54, 0x0E)
    a.jnz("wreg_reject")
    a.label("wreg_exec")
    a.mov_dptr(0x0481)
    a.emit(0xE0, 0xFF, 0xC0, 0x07)
    a.emit(0xA3, 0xE0, 0xFD)
    a.emit(0xA3, 0xE0, 0xFB)
    a.lcall(0xE74F)
    a.emit(0x7F, 0x05)
    a.lcall("send_hdr")
    a.emit(0xD0, 0x07)
    a.ljmp("uart_send")
    a.label("wreg_reject")
    a.emit(0x7F, 0x05)
    a.ljmp("send_err")

    # CMD 0x06: SWEEP_SET_START
    a.label("cmd_sweep_start")
    a.lcall("is_tx_active")
    a.jnc("sws_ok")
    a.emit(0x7F, 0x06)
    a.ljmp("send_err")
    a.label("sws_ok")
    a.lcall("copy_arg5_to_scratch")
    a.emit(0x7F, 0x06)
    a.lcall("send_hdr")
    a.emit(0x7F, 0x00)
    a.ljmp("uart_send")

    # CMD 0x07: SWEEP_RUN
    a.label("cmd_sweep_run")
    a.lcall("is_tx_active")
    a.jc("swr_reject")
    a.mov_dptr(0x0484)
    a.emit(0xE0)
    a.jz("swr_reject")
    a.mov_dptr(0x0481)
    a.emit(0xE0, 0xFC, 0xA3, 0xE0, 0xFD, 0xA3, 0xE0, 0xFE, 0xA3, 0xE0, 0xFF)
    a.mov_dptr(SCRATCH_STEP)
    a.emit(0xEC, 0xF0, 0xA3, 0xED, 0xF0, 0xA3, 0xEE, 0xF0, 0xA3, 0xEF, 0xF0)
    a.emit(0xC0, 0x07, 0x7F, 0x07)
    a.lcall("send_hdr")
    a.emit(0xD0, 0x07)
    a.lcall("uart_send")

    a.label("swr_loop")
    a.lcall("is_tx_active")
    a.jc("swr_tx_abort")
    a.lcall("bk_tune_rx_pll")
    a.mov_dptr(0x02F6)
    a.lcall("send_xdata_pair")
    a.mov_dptr(SCRATCH_STEP + 2)
    a.emit(0xE0, 0xF8)
    a.mov_dptr(SCRATCH_FREQ + 3)
    a.emit(0xE0, 0x28, 0xF0)
    a.mov_dptr(SCRATCH_STEP + 1)
    a.emit(0xE0, 0xF8)
    a.mov_dptr(SCRATCH_FREQ + 2)
    a.emit(0xE0, 0x38, 0xF0)
    a.mov_dptr(SCRATCH_STEP)
    a.emit(0xE0, 0xF8)
    a.mov_dptr(SCRATCH_FREQ + 1)
    a.emit(0xE0, 0x38, 0xF0)
    a.mov_dptr(SCRATCH_FREQ)
    a.emit(0xE0, 0x34, 0x00, 0xF0)
    a.sjmp("swr_next")

    a.label("swr_tx_abort")
    a.emit(0x7F, 0xFF)
    a.lcall("uart_send")
    a.emit(0x7F, 0xFF)
    a.lcall("uart_send")

    a.label("swr_next")
    a.lcall(0xF040)
    a.mov_dptr(SCRATCH_COUNT)
    a.emit(0xE0, 0x14, 0xF0)
    a.jnz("swr_loop")
    a.emit(0x22)

    a.label("swr_reject")
    a.emit(0x7F, 0x07)
    a.ljmp("send_err")

    # CMD 0x08: RESTORE_RX
    a.label("cmd_restore_rx")
    a.lcall("is_tx_active")
    a.jnc("rst_ok")
    a.emit(0x7F, 0x08)
    a.ljmp("send_err")
    a.label("rst_ok")
    a.lcall(0x849A)
    a.emit(0x7F, 0x08)
    a.lcall("send_hdr")
    a.emit(0x7F, 0x00)
    a.ljmp("uart_send")

    # CMD 0x09: SET_VFO_FREQ(f3,f2,f1,f0,mod)
    # Uses factory ROM routines: 0xC038 (bin->BCD), 0x3AB7 (BCD->bin+calibrated PLL),
    # 0xABAA (sync active VFO->0x011F..0x012E), 0x849A (Radio_EnterRX), 0xC452 (full LCD redraw).
    a.label("cmd_set_vfo_freq")
    a.lcall("is_tx_active")
    a.jnc("vfo_ok")
    a.emit(0x7F, 0x09)
    a.ljmp("send_err")
    a.label("vfo_ok")
    a.lcall("copy_arg5_to_scratch")  # SCRATCH_FREQ[0..3]=f3..f0 (BE 10 Hz), SCRATCH_DELAY=mod
    a.mov_dptr(SCRATCH_FREQ)
    a.lcall(0x2A07)                  # R4..R7 = SCRATCH_FREQ[0..3]
    a.mov_dptr(0x0457)
    a.lcall(0x3640)                  # XDATA[0x0457..0x045A] = R4..R7
    a.lcall(0xC038)                  # Convert 32-bit 10Hz freq -> packed BCD at 0x0123..0x0126
    a.mov_dptr(0x0123)
    a.lcall(0x2A07)                  # R4=[0x0123]..R7=[0x0126] (LE packed BCD)
    a.mov_dptr(0x00B8)
    a.emit(0xE0)                     # A = XDATA[0x00B8] (bit 0: 0=VFO A, 1=VFO B)
    a.jb(0xE0, "vfo_write_b")
    # VFO A (0x00B8 bit 0 == 0): RX BCD 0x00DD..0x00E0, TX BCD 0x00E1..0x00E4
    a.mov_dptr(0x00DD)
    a.lcall(0x3640)
    a.mov_dptr(0x00E1)
    a.lcall(0x3640)
    a.emit(0xC2, 0x67)               # CLR 0x67 (select VFO A for 0x3AB7)
    a.sjmp("vfo_compute")
    # VFO B (0x00B8 bit 0 == 1): RX BCD 0x00FC..0x00FF, TX BCD 0x0100..0x0103
    a.label("vfo_write_b")
    a.mov_dptr(0x00FC)
    a.lcall(0x3640)
    a.mov_dptr(0x0100)
    a.lcall(0x3640)
    a.emit(0xD2, 0x67)               # SETB 0x67 (select VFO B for 0x3AB7)
    a.label("vfo_compute")
    a.lcall(0x3AB7)                  # Recompute binary freq (0x0175/0x0179) + calibrated PLL regs
    a.lcall(0xABAA)                  # Sync active VFO -> 0x011F..0x012E (LCD BCD) + 0x0155
    a.lcall(0xF040)                  # WDT_Kick
    a.lcall(0x849A)                  # Factory Radio_EnterRX (updates BK4819 + filters + squelch)
    a.mov_dptr(SCRATCH_DELAY)        # mod byte (0=FM, 1=AM, 0xFF=auto)
    a.emit(0xE0)
    a.cjne_a_imm(0xFF, "vfo_set_mod")
    a.sjmp("vfo_redraw")
    a.label("vfo_set_mod")
    a.emit(0xFF, 0x7E, 0x00)         # R7=mod, R6=0
    a.lcall(0xD432)                  # BK4819_SetModulation
    a.label("vfo_redraw")
    a.emit(0xC2, 0x68)               # CLR 0x68 (redraw VFO without blanking entire LCD)
    a.lcall(0xC452)                  # Full main-screen LCD redraw (draws 0x011F..0x0122!)
    a.lcall(0xF040)                  # WDT_Kick
    a.emit(0x7F, 0x09)
    a.lcall("send_hdr")
    a.emit(0x7F, 0x00)
    a.ljmp("uart_send")

    # CMD 0x0A: SET_AUDIO_MONITOR(en) -> en=1 forces SQL=0 (speaker open), en=0 restores SQL
    a.label("cmd_set_monitor")
    a.lcall("is_tx_active")
    a.jnc("mon_ok")
    a.emit(0x7F, 0x0A)
    a.ljmp("send_err")
    a.label("mon_ok")
    a.mov_dptr(0x0481)
    a.emit(0xE0)                    # A = en
    a.jz("mon_off")
    # Save current squelch (0x014C) if non-zero, then set 0x014C = 0
    a.mov_dptr(0x014C)
    a.emit(0xE0)
    a.jz("mon_apply_on")
    a.mov_dptr(SCRATCH_SAVED_SQL)
    a.emit(0xF0)
    a.label("mon_apply_on")
    a.mov_dptr(0x014C)
    a.emit(0xE4, 0xF0)              # SQL = 0 (Monitor open!)
    a.lcall(0x849A)                 # Re-enter RX -> sets bit 0x2B=1 & opens speaker
    a.emit(0x7F, 0x0A)
    a.lcall("send_hdr")
    a.emit(0x7F, 0x01)
    a.ljmp("uart_send")
    a.label("mon_off")
    a.mov_dptr(SCRATCH_SAVED_SQL)
    a.emit(0xE0)
    a.jnz("mon_restore_val")
    a.emit(0x74, 0x03)              # default SQL = 3
    a.label("mon_restore_val")
    a.mov_dptr(0x014C)
    a.emit(0xF0)
    a.lcall(0x849A)
    a.emit(0x7F, 0x0A)
    a.lcall("send_hdr")
    a.emit(0x7F, 0x00)
    a.ljmp("uart_send")

    return a.assemble()


def patch_firmware(src: Path, dst: Path, unlock_rx: bool = True) -> None:
    raw = src.read_bytes()
    if len(raw) != EXPECTED_SIZE:
        raise SystemExit(f"Unexpected firmware size: {len(raw):#x} != {EXPECTED_SIZE:#x}")

    for off, expected in HOOKS.items():
        actual = raw[off : off + len(expected)]
        if actual != expected:
            raise SystemExit(f"Mismatch at {off:#06x}: {actual.hex()} != {expected.hex()}")

    if unlock_rx:
        for off in RX_108_LOCS:
            actual = raw[off : off + len(ORIG_108_MHZ)]
            if actual != ORIG_108_MHZ:
                raise SystemExit(f"RX limit mismatch at {off:#06x}: {actual.hex()}")

    cave_bytes, labels = build_code_cave()
    pad = bytes([0xFF]) * (CODE_CAVE_START - len(raw))
    buf = bytearray(raw + pad + cave_bytes)

    assert len(buf) < BOOTLOADER_LIMIT, f"Code cave too large: {len(buf):#x} >= {BOOTLOADER_LIMIT:#x}"

    def addr_bytes(opcode: int, addr: int) -> bytes:
        return bytes((opcode, (addr >> 8) & 0xFF, addr & 0xFF))

    # UART0 hooks
    buf[0xD014 : 0xD014 + 8] = addr_bytes(0x02, labels["hook_u0_magic"]) + b"\x00" * 5
    buf[0xDD24 : 0xDD24 + 6] = addr_bytes(0x02, labels["hook_u0_pkt_len"]) + b"\x00" * 3
    buf[0xD035 : 0xD035 + 3] = addr_bytes(0x12, labels["hook_u0_dispatch"])

    # UART1 hooks (wired USB-C / K-port)
    buf[0xD73C : 0xD73C + 6] = addr_bytes(0x02, labels["hook_u1_pkt_len"]) + b"\x00" * 3
    buf[0xD515 : 0xD515 + 3] = addr_bytes(0x12, labels["hook_u1_dispatch"])

    if unlock_rx:
        for off in RX_108_LOCS:
            buf[off : off + len(NEW_18_MHZ)] = NEW_18_MHZ

    dst.write_bytes(buf)
    print(f"Patched firmware v2.3 (UART1+UART0 + VFO BCD/LCD + Audio Monitor) written to {dst}")
    print(f"Final size: {len(buf)} bytes ({len(buf):#x}), free before 0xF800: {0xF800 - len(buf)} bytes")
    for k in (
        "hook_u0_magic", "hook_u0_pkt_len", "hook_u0_dispatch",
        "hook_u1_pkt_len", "hook_u1_dispatch", "uart_send",
        "is_tx_active", "bk_tune_rx_pll",
        "cmd_get_status", "cmd_tune_rssi", "cmd_set_mod",
        "cmd_read_reg", "cmd_write_reg", "cmd_sweep_start", "cmd_sweep_run",
        "cmd_restore_rx", "cmd_set_vfo_freq", "cmd_set_monitor",
    ):
        print(f"  {k:20s} @ {labels[k]:#06x}")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--src", type=Path, default=Path("/home/sergio/tdh3_re/H3_250317.BIN"))
    p.add_argument("--dst", type=Path, default=Path("/home/sergio/tdh3_re/H3_250317_SDR.BIN"))
    p.add_argument("--no-unlock-rx", action="store_true")
    args = p.parse_args()
    patch_firmware(args.src, args.dst, unlock_rx=not args.no_unlock_rx)
