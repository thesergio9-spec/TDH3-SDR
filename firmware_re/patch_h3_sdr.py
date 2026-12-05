#!/usr/bin/env python3
"""Patcher v2 for TIDRADIO TD-H3 H3_250317.BIN.

Features:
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
BOOTLOADER_LIMIT = 0xF400

HOOKS = {
    0xD014: bytes.fromhex("90047FE064506006"),
    0xDD24: bytes.fromhex("7016751B0722"),
    0xD035: bytes.fromhex("12C13F"),
}

RX_108_LOCS = (0x2A46, 0x2ACC, 0x2B09)
ORIG_108_MHZ = bytes.fromhex("7F807ECB7DA47C00")  # 108.00000 MHz (10 Hz units)
NEW_18_MHZ = bytes.fromhex("7F407E777D1B7C00")    # 18.00000 MHz (10 Hz units)

# Scratch RAM inside unused upper section of 37-byte UART buffer (0x047F..0x04A3)
SCRATCH_FREQ = 0x0490   # 4 bytes big-endian (10 Hz units)
SCRATCH_DELAY = 0x0494  # 1 byte settle loops
SCRATCH_STEP = 0x0495   # 3 bytes big-endian (10 Hz units)
SCRATCH_COUNT = 0x0498  # 1 byte remaining bins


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

    # Hook 1: UART_Poll magic check (0x50 'P' or 0x53 'S')
    a.label("hook_uart_magic")
    a.mov_dptr(0x047F)
    a.emit(0xE0)                    # MOVX A, @DPTR
    a.cjne_a_imm(0x50, "chk_s_magic")
    a.ljmp(0xD022)
    a.label("chk_s_magic")
    a.cjne_a_imm(0x53, "not_magic")
    a.ljmp(0xD022)
    a.label("not_magic")
    a.ljmp(0xD01C)

    # Hook 2: UART_GetPacketLen (after ADD A,#0x5A: 0x00='P', 0x03='S')
    a.label("hook_pkt_len")
    a.jz("pkt_len_7")
    a.cjne_a_imm(0x03, "pkt_invalid")
    a.label("pkt_len_7")
    a.emit(0x75, 0x1B, 0x07)        # MOV 0x1B, #0x07
    a.emit(0x22)                    # RET
    a.label("pkt_invalid")
    a.ljmp(0xDD3C)

    # Hook 3: SDR command dispatcher (replaces LCALL 0xC13F at 0xD035)
    a.label("hook_sdr_dispatch")
    a.mov_dptr(0x047F)
    a.emit(0xE0)
    a.cjne_a_imm(0x53, "not_sdr")
    a.sjmp("is_sdr")
    a.label("not_sdr")
    a.ljmp(0xC13F)

    a.label("is_sdr")
    a.emit(0xE4, 0xF0)              # CLR A; MOVX @DPTR, A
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
    a.cjne_a_imm(0x08, "cmd_ret")
    a.ljmp("cmd_restore_rx")
    a.label("cmd_ret")
    a.emit(0x22)                    # RET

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
    a.emit(0xC0, 0x07)              # PUSH R7
    a.emit(0x7F, 0xEE)              # MOV R7, #0xEE
    a.lcall("send_hdr")
    a.emit(0xD0, 0x07)              # POP R7
    a.ljmp(0xF035)

    # Helper: send_hdr(R7=cmd) -> sends 0x53, R7
    a.label("send_hdr")
    a.emit(0xC0, 0x07)
    a.emit(0x7F, 0x53)
    a.lcall(0xF035)
    a.emit(0xD0, 0x07)
    a.ljmp(0xF035)

    # Helper: send_xdata_pair(DPTR) -> sends @DPTR, @(DPTR+1)
    a.label("send_xdata_pair")
    a.emit(0xE0, 0xFF)              # MOVX A,@DPTR; MOV R7,A
    a.emit(0xC0, 0x82, 0xC0, 0x83)  # PUSH DPL; PUSH DPH
    a.lcall(0xF035)
    a.emit(0xD0, 0x83, 0xD0, 0x82)  # POP DPH; POP DPL
    a.emit(0xA3, 0xE0, 0xFF)        # INC DPTR; MOVX A,@DPTR; MOV R7,A
    a.ljmp(0xF035)

    # Helper: copy_arg5_to_scratch -> copies XDATA[0x0481..0x0485] to SCRATCH_FREQ..SCRATCH_DELAY
    a.label("copy_arg5_to_scratch")
    a.emit(0x7E, 0x05)              # MOV R6, #5
    a.emit(0x7D, 0x00)              # MOV R5, #0 (offset)
    a.label("copy5_loop")
    a.emit(0x74, 0x81, 0x2D, 0xF5, 0x82)  # MOV A,#0x81; ADD A,R5; MOV DPL,A
    a.emit(0x75, 0x83, 0x04)        # MOV DPH,#0x04
    a.emit(0xE0, 0xFC)              # MOVX A,@DPTR; MOV R4,A
    a.emit(0x74, SCRATCH_FREQ & 0xFF, 0x2D, 0xF5, 0x82)
    a.emit(0xEC, 0xF0)              # MOV A,R4; MOVX @DPTR,A
    a.emit(0x0D)                    # INC R5
    a.djnz_r(6, "copy5_loop")
    a.emit(0x22)                    # RET

    # Helper: bk_tune_rx_pll -> tunes RX-only using SCRATCH_FREQ[4] + SCRATCH_DELAY, reads Reg 0x67
    a.label("bk_tune_rx_pll")
    a.emit(0xC2, 0xAF)              # CLR EA (protect bit-bang SPI)
    # Reg 0x37 = 0x1F0F (ensure BK4819 RX awake from battery save)
    a.emit(0x7B, 0x0F, 0x7D, 0x1F, 0x7F, 0x37)
    a.lcall(0xE74F)
    # Reg 0x30 = 0x0000 (factory PLL/DSP reset)
    a.emit(0x7B, 0x00, 0x7D, 0x00, 0x7F, 0x30)
    a.lcall(0xE74F)
    # Reg 0x39 = SCRATCH_FREQ[0..1]
    a.mov_dptr(SCRATCH_FREQ)
    a.emit(0xE0, 0xFD, 0xA3, 0xE0, 0xFB, 0x7F, 0x39)
    a.lcall(0xE74F)
    # Reg 0x38 = SCRATCH_FREQ[2..3]
    a.mov_dptr(SCRATCH_FREQ + 2)
    a.emit(0xE0, 0xFD, 0xA3, 0xE0, 0xFB, 0x7F, 0x38)
    a.lcall(0xE74F)
    # Reg 0x30 = 0xBFF1 (factory RX-only enable; zero TX/PA bits!)
    a.emit(0x7B, 0xF1, 0x7D, 0xBF, 0x7F, 0x30)
    a.lcall(0xE74F)
    a.emit(0xD2, 0xAF)              # SETB EA
    # Settle delay loop with WDT_Kick
    a.mov_dptr(SCRATCH_DELAY)
    a.emit(0xE0)
    a.jz("pll_read_rssi")
    a.emit(0xFE)                    # MOV R6, A
    a.label("pll_outer")
    a.emit(0x7C, 0xFF)              # MOV R4, #0xFF
    a.label("pll_inner")
    a.djnz_r(4, "pll_inner")
    a.emit(0xC0, 0x06)              # PUSH R6
    a.lcall(0xF040)                 # WDT_Kick
    a.emit(0xD0, 0x06)              # POP R6
    a.djnz_r(6, "pll_outer")
    a.label("pll_read_rssi")
    a.emit(0xC2, 0xAF)              # CLR EA
    a.emit(0x7F, 0x67)              # Reg 0x67 (RSSI)
    a.lcall(0xC8FC)
    a.emit(0xD2, 0xAF, 0x22)        # SETB EA; RET

    # CMD 0x01: GET_STATUS (13 bytes)
    # 53 01 rx_freq[4](0x0309..0x030C) rssi[2] noise[2] smeter[1] sysmode[1] flags[1]
    a.label("cmd_get_status")
    a.emit(0x7F, 0x01)
    a.lcall("send_hdr")
    a.mov_dptr(0x0309)              # Active RX frequency
    a.lcall("send_xdata_pair")
    a.mov_dptr(0x030B)
    a.lcall("send_xdata_pair")
    a.emit(0x7F, 0x67)              # RSSI
    a.lcall(0xC8FC)
    a.mov_dptr(0x02F6)
    a.lcall("send_xdata_pair")
    a.emit(0x7F, 0x64)              # Noise / Glitch
    a.lcall(0xC8FC)
    a.mov_dptr(0x02F6)
    a.lcall("send_xdata_pair")
    a.mov_dptr(0x02BF)              # S-meter bars
    a.emit(0xE0, 0xFF)
    a.lcall(0xF035)
    a.mov_dptr(0x0143)              # System mode
    a.emit(0xE0, 0xFF)
    a.lcall(0xF035)
    # Flags byte: bit0 = TX_ACTIVE, bit1 = RX_AWAKE (bit 0x27)
    a.emit(0xE4)                    # CLR A
    a.lcall("is_tx_active")
    a.jnc("st_no_tx")
    a.emit(0x44, 0x01)              # ORL A, #0x01
    a.label("st_no_tx")
    a.jnb(0x27, "st_no_rx")
    a.emit(0x44, 0x02)              # ORL A, #0x02
    a.label("st_no_rx")
    a.emit(0xFF)                    # MOV R7, A
    a.ljmp(0xF035)

    # CMD 0x02: TUNE_AND_RSSI(f3,f2,f1,f0,delay) -> 53 02 rssi_hi rssi_lo (or 53 EE 02)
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

    # CMD 0x03: SET_MOD(mode) -> 53 03 mode (or 53 EE 03)
    a.label("cmd_set_mod")
    a.lcall("is_tx_active")
    a.jnc("mod_ok")
    a.emit(0x7F, 0x03)
    a.ljmp("send_err")
    a.label("mod_ok")
    a.mov_dptr(0x0481)
    a.emit(0xE0, 0xFF, 0x7E, 0x00)  # R7=mode, R6=0
    a.emit(0xC0, 0x07)              # PUSH R7
    a.lcall(0xD432)                 # BK4819_SetModulation
    a.emit(0x7F, 0x03)
    a.lcall("send_hdr")
    a.emit(0xD0, 0x07)              # POP R7
    a.ljmp(0xF035)

    # CMD 0x04: READ_BK_REG(reg) -> 53 04 hi lo (read-only, always safe)
    a.label("cmd_read_reg")
    a.mov_dptr(0x0481)
    a.emit(0xE0, 0xFF)
    a.lcall(0xC8FC)
    a.emit(0x7F, 0x04)
    a.lcall("send_hdr")
    a.mov_dptr(0x02F6)
    a.ljmp("send_xdata_pair")

    # CMD 0x05: WRITE_BK_REG(reg, hi, lo) -> blocks TX active, Reg 0x36, and TX/PA bits on Reg 0x30
    a.label("cmd_write_reg")
    a.lcall("is_tx_active")
    a.jc("wreg_reject")
    a.mov_dptr(0x0481)
    a.emit(0xE0)                    # A = reg
    a.cjne_a_imm(0x36, "wreg_chk30")
    a.sjmp("wreg_reject")
    a.label("wreg_chk30")
    a.cjne_a_imm(0x30, "wreg_exec")
    # Check TX/PA mask 0x400E on Reg 0x30 (hi & 0x40 != 0 || lo & 0x0E != 0)
    a.mov_dptr(0x0482)
    a.emit(0xE0, 0x54, 0x40)        # ANL A, #0x40
    a.jnz("wreg_reject")
    a.emit(0xA3, 0xE0, 0x54, 0x0E)  # INC DPTR; MOVX A,@DPTR; ANL A,#0x0E
    a.jnz("wreg_reject")
    a.label("wreg_exec")
    a.mov_dptr(0x0481)
    a.emit(0xE0, 0xFF, 0xC0, 0x07)  # R7=reg; PUSH R7
    a.emit(0xA3, 0xE0, 0xFD)        # R5=hi
    a.emit(0xA3, 0xE0, 0xFB)        # R3=lo
    a.lcall(0xE74F)
    a.emit(0x7F, 0x05)
    a.lcall("send_hdr")
    a.emit(0xD0, 0x07)
    a.ljmp(0xF035)
    a.label("wreg_reject")
    a.emit(0x7F, 0x05)
    a.ljmp("send_err")

    # CMD 0x06: SWEEP_SET_START(f3,f2,f1,f0,delay) -> 53 06 00 (or 53 EE 06)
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
    a.ljmp(0xF035)

    # CMD 0x07: SWEEP_RUN(step2,step1,step0,count,flags) -> 53 07 <count> + count*2 bytes RSSI
    # (or 53 EE 07 if TX active at start; 0xFFFF sentinel per remaining bin if TX activates mid-sweep)
    a.label("cmd_sweep_run")
    a.lcall("is_tx_active")
    a.jc("swr_reject")
    a.mov_dptr(0x0484)              # count
    a.emit(0xE0)
    a.jz("swr_reject")              # count == 0 invalid
    # Copy step[3] (0x0481..0x0483) and count (0x0484) to SCRATCH_STEP..SCRATCH_COUNT
    a.mov_dptr(0x0481)
    a.emit(0xE0, 0xFC)              # R4 = step2
    a.emit(0xA3, 0xE0, 0xFD)        # R5 = step1
    a.emit(0xA3, 0xE0, 0xFE)        # R6 = step0
    a.emit(0xA3, 0xE0, 0xFF)        # R7 = count
    a.mov_dptr(SCRATCH_STEP)
    a.emit(0xEC, 0xF0, 0xA3)        # step2
    a.emit(0xED, 0xF0, 0xA3)        # step1
    a.emit(0xEE, 0xF0, 0xA3)        # step0
    a.emit(0xEF, 0xF0)              # count -> SCRATCH_COUNT
    # Send response header: 53 07 <count>
    a.emit(0xC0, 0x07)              # PUSH R7 (count)
    a.emit(0x7F, 0x07)
    a.lcall("send_hdr")
    a.emit(0xD0, 0x07)              # POP R7 (count)
    a.lcall(0xF035)

    a.label("swr_loop")
    a.lcall("is_tx_active")
    a.jc("swr_tx_abort")
    a.lcall("bk_tune_rx_pll")
    a.mov_dptr(0x02F6)
    a.lcall("send_xdata_pair")
    # curFreq += step (32-bit big-endian at SCRATCH_FREQ + 24-bit big-endian at SCRATCH_STEP)
    a.mov_dptr(SCRATCH_STEP + 2)    # step0 (LSB)
    a.emit(0xE0, 0xF8)              # MOV R0, A
    a.mov_dptr(SCRATCH_FREQ + 3)    # freq LSB
    a.emit(0xE0, 0x28, 0xF0)        # ADD A, R0; MOVX @DPTR, A
    a.mov_dptr(SCRATCH_STEP + 1)    # step1
    a.emit(0xE0, 0xF8)
    a.mov_dptr(SCRATCH_FREQ + 2)
    a.emit(0xE0, 0x38, 0xF0)        # ADDC A, R0; MOVX @DPTR, A
    a.mov_dptr(SCRATCH_STEP)        # step2
    a.emit(0xE0, 0xF8)
    a.mov_dptr(SCRATCH_FREQ + 1)
    a.emit(0xE0, 0x38, 0xF0)        # ADDC A, R0; MOVX @DPTR, A
    a.mov_dptr(SCRATCH_FREQ)        # freq MSB
    a.emit(0xE0, 0x34, 0x00, 0xF0)  # ADDC A, #0; MOVX @DPTR, A
    a.sjmp("swr_next")

    a.label("swr_tx_abort")
    # TX started mid-sweep: do NOT touch RF; stream 0xFFFF sentinel to preserve byte framing
    a.emit(0x7F, 0xFF)
    a.lcall(0xF035)
    a.emit(0x7F, 0xFF)
    a.lcall(0xF035)

    a.label("swr_next")
    a.lcall(0xF040)                 # WDT_Kick
    a.mov_dptr(SCRATCH_COUNT)
    a.emit(0xE0, 0x14, 0xF0)        # MOVX A,@DPTR; DEC A; MOVX @DPTR,A
    a.jnz("swr_loop")
    a.emit(0x22)                    # RET

    a.label("swr_reject")
    a.emit(0x7F, 0x07)
    a.ljmp("send_err")

    # CMD 0x08: RESTORE_RX -> calls factory Radio_EnterRX (0x849A) if not TX
    a.label("cmd_restore_rx")
    a.lcall("is_tx_active")
    a.jnc("rst_ok")
    a.emit(0x7F, 0x08)
    a.ljmp("send_err")
    a.label("rst_ok")
    a.lcall(0x849A)                 # Factory Radio_EnterRX (restores VFO, filters, Reg 0x30=0xBFF1)
    a.emit(0x7F, 0x08)
    a.lcall("send_hdr")
    a.emit(0x7F, 0x00)
    a.ljmp(0xF035)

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

    buf[0xD014 : 0xD014 + 8] = addr_bytes(0x02, labels["hook_uart_magic"]) + b"\x00" * 5
    buf[0xDD24 : 0xDD24 + 6] = addr_bytes(0x02, labels["hook_pkt_len"]) + b"\x00" * 3
    buf[0xD035 : 0xD035 + 3] = addr_bytes(0x12, labels["hook_sdr_dispatch"])

    if unlock_rx:
        for off in RX_108_LOCS:
            buf[off : off + len(NEW_18_MHZ)] = NEW_18_MHZ

    dst.write_bytes(buf)
    print(f"Patched firmware v2 written to {dst}")
    print(f"Final size: {len(buf)} bytes ({len(buf):#x}), free before 0xF800: {0xF800 - len(buf)} bytes")
    for k in (
        "hook_uart_magic", "hook_pkt_len", "hook_sdr_dispatch", "is_tx_active",
        "bk_tune_rx_pll", "cmd_get_status", "cmd_tune_rssi", "cmd_set_mod",
        "cmd_read_reg", "cmd_write_reg", "cmd_sweep_start", "cmd_sweep_run", "cmd_restore_rx",
    ):
        print(f"  {k:20s} @ {labels[k]:#06x}")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--src", type=Path, default=Path("/home/sergio/tdh3_re/H3_250317.BIN"))
    p.add_argument("--dst", type=Path, default=Path("/home/sergio/tdh3_re/H3_250317_SDR.BIN"))
    p.add_argument("--no-unlock-rx", action="store_true")
    args = p.parse_args()
    patch_firmware(args.src, args.dst, unlock_rx=not args.no_unlock_rx)
