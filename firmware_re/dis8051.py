#!/usr/bin/env python3
"""Minimal 8051 (MCS-51) disassembler & xref helper for TD-H3 firmware."""
import sys

# (mnemonic, length, operand_format)
# operand types: None, 'addr11', 'addr16', 'rel', 'dir', 'imm', 'bit', 'dir_dir', 'dir_imm', 'imm16'
OPCODES = [None] * 256

def _init():
    # Base table for all 256 opcodes
    table = {
        0x00: ("NOP", 1),
        0x02: ("LJMP", 3, "addr16"),
        0x03: ("RR A", 1),
        0x04: ("INC A", 1),
        0x05: ("INC", 2, "dir"),
        0x06: ("INC @R0", 1), 0x07: ("INC @R1", 1),
        0x10: ("JBC", 3, "bit_rel"),
        0x12: ("LCALL", 3, "addr16"),
        0x13: ("RRC A", 1),
        0x14: ("DEC A", 1),
        0x15: ("DEC", 2, "dir"),
        0x16: ("DEC @R0", 1), 0x17: ("DEC @R1", 1),
        0x20: ("JB", 3, "bit_rel"),
        0x22: ("RET", 1),
        0x23: ("RL A", 1),
        0x24: ("ADD A,#", 2, "imm"),
        0x25: ("ADD A,", 2, "dir"),
        0x26: ("ADD A,@R0", 1), 0x27: ("ADD A,@R1", 1),
        0x30: ("JNB", 3, "bit_rel"),
        0x32: ("RETI", 1),
        0x33: ("RLC A", 1),
        0x34: ("ADDC A,#", 2, "imm"),
        0x35: ("ADDC A,", 2, "dir"),
        0x36: ("ADDC A,@R0", 1), 0x37: ("ADDC A,@R1", 1),
        0x40: ("JC", 2, "rel"),
        0x42: ("ORL", 2, "dir_A"),
        0x43: ("ORL", 3, "dir_imm"),
        0x44: ("ORL A,#", 2, "imm"),
        0x45: ("ORL A,", 2, "dir"),
        0x46: ("ORL A,@R0", 1), 0x47: ("ORL A,@R1", 1),
        0x50: ("JNC", 2, "rel"),
        0x52: ("ANL", 2, "dir_A"),
        0x53: ("ANL", 3, "dir_imm"),
        0x54: ("ANL A,#", 2, "imm"),
        0x55: ("ANL A,", 2, "dir"),
        0x56: ("ANL A,@R0", 1), 0x57: ("ANL A,@R1", 1),
        0x60: ("JZ", 2, "rel"),
        0x62: ("XRL", 2, "dir_A"),
        0x63: ("XRL", 3, "dir_imm"),
        0x64: ("XRL A,#", 2, "imm"),
        0x65: ("XRL A,", 2, "dir"),
        0x66: ("XRL A,@R0", 1), 0x67: ("XRL A,@R1", 1),
        0x70: ("JNZ", 2, "rel"),
        0x72: ("ORL C,", 2, "bit"),
        0x73: ("JMP @A+DPTR", 1),
        0x74: ("MOV A,#", 2, "imm"),
        0x75: ("MOV", 3, "dir_imm"),
        0x76: ("MOV @R0,#", 2, "imm"), 0x77: ("MOV @R1,#", 2, "imm"),
        0x80: ("SJMP", 2, "rel"),
        0x82: ("ANL C,", 2, "bit"),
        0x83: ("MOVC A,@A+PC", 1),
        0x84: ("DIV AB", 1),
        0x85: ("MOV", 3, "dir_dir"),
        0x86: ("MOV", 2, "dir_atR0"), 0x87: ("MOV", 2, "dir_atR1"),
        0x90: ("MOV DPTR,#", 3, "imm16"),
        0x92: ("MOV", 2, "bit_C"),
        0x93: ("MOVC A,@A+DPTR", 1),
        0x94: ("SUBB A,#", 2, "imm"),
        0x95: ("SUBB A,", 2, "dir"),
        0x96: ("SUBB A,@R0", 1), 0x97: ("SUBB A,@R1", 1),
        0xA0: ("ORL C,/", 2, "bit"),
        0xA2: ("MOV C,", 2, "bit"),
        0xA3: ("INC DPTR", 1),
        0xA4: ("MUL AB", 1),
        0xA5: ("DB 0xA5", 1),
        0xA6: ("MOV @R0,", 2, "dir"), 0xA7: ("MOV @R1,", 2, "dir"),
        0xB0: ("ANL C,/", 2, "bit"),
        0xB2: ("CPL", 2, "bit"),
        0xB3: ("CPL C", 1),
        0xB4: ("CJNE A,#", 3, "imm_rel"),
        0xB5: ("CJNE A,", 3, "dir_rel"),
        0xB6: ("CJNE @R0,#", 3, "imm_rel"), 0xB7: ("CJNE @R1,#", 3, "imm_rel"),
        0xC0: ("PUSH", 2, "dir"),
        0xC2: ("CLR", 2, "bit"),
        0xC3: ("CLR C", 1),
        0xC4: ("SWAP A", 1),
        0xC5: ("XCH A,", 2, "dir"),
        0xC6: ("XCH A,@R0", 1), 0xC7: ("XCH A,@R1", 1),
        0xD0: ("POP", 2, "dir"),
        0xD2: ("SETB", 2, "bit"),
        0xD3: ("SETB C", 1),
        0xD4: ("DA A", 1),
        0xD5: ("DJNZ", 3, "dir_rel"),
        0xD6: ("XCHD A,@R0", 1), 0xD7: ("XCHD A,@R1", 1),
        0xE0: ("MOVX A,@DPTR", 1),
        0xE2: ("MOVX A,@R0", 1), 0xE3: ("MOVX A,@R1", 1),
        0xE4: ("CLR A", 1),
        0xE5: ("MOV A,", 2, "dir"),
        0xE6: ("MOV A,@R0", 1), 0xE7: ("MOV A,@R1", 1),
        0xF0: ("MOVX @DPTR,A", 1),
        0xF2: ("MOVX @R0,A", 1), 0xF3: ("MOVX @R1,A", 1),
        0xF4: ("CPL A", 1),
        0xF5: ("MOV", 2, "dir_A"),
        0xF6: ("MOV @R0,A", 1), 0xF7: ("MOV @R1,A", 1),
    }
    for op, val in table.items():
        OPCODES[op] = val

    # AJMP / ACALL
    for hi in range(8):
        OPCODES[(hi << 5) | 0x01] = ("AJMP", 2, "addr11")
        OPCODES[(hi << 5) | 0x11] = ("ACALL", 2, "addr11")

    # R0..R7 groups
    r_ops = [
        (0x08, "INC R{r}", 1, None),
        (0x18, "DEC R{r}", 1, None),
        (0x28, "ADD A,R{r}", 1, None),
        (0x38, "ADDC A,R{r}", 1, None),
        (0x48, "ORL A,R{r}", 1, None),
        (0x58, "ANL A,R{r}", 1, None),
        (0x68, "XRL A,R{r}", 1, None),
        (0x78, "MOV R{r},#", 2, "imm"),
        (0x88, "MOV", 2, "dir_R"),
        (0x98, "SUBB A,R{r}", 1, None),
        (0xA8, "MOV R{r},", 2, "dir"),
        (0xB8, "CJNE R{r},#", 3, "imm_rel"),
        (0xC8, "XCH A,R{r}", 1, None),
        (0xD8, "DJNZ R{r},", 2, "rel"),
        (0xE8, "MOV A,R{r}", 1, None),
        (0xF8, "MOV R{r},A", 1, None),
    ]
    for base, fmt, ln, mode in r_ops:
        for r in range(8):
            m = fmt.format(r=r)
            if mode == "dir_R":
                OPCODES[base + r] = (f"MOV {{dir}},R{r}", ln, "fmt_dir")
            elif mode:
                OPCODES[base + r] = (m, ln, mode)
            else:
                OPCODES[base + r] = (m, ln)

_init()

def disasm_one(data, pc):
    if pc >= len(data):
        return None, 1
    op = data[pc]
    info = OPCODES[op]
    mnem = info[0]
    ln = info[1]
    mode = info[2] if len(info) > 2 else None
    if pc + ln > len(data):
        return f"DB 0x{op:02X}", 1
    b1 = data[pc + 1] if ln >= 2 else 0
    b2 = data[pc + 2] if ln >= 3 else 0

    def rel(off, base):
        s = off - 256 if off >= 128 else off
        return base + s

    if mode is None:
        return mnem, ln
    if mode == "addr16":
        return f"{mnem} 0x{(b1 << 8) | b2:04X}", ln
    if mode == "imm16":
        return f"{mnem}0x{(b1 << 8) | b2:04X}", ln
    if mode == "addr11":
        target = ((pc + 2) & 0xF800) | ((op >> 5) << 8) | b1
        return f"{mnem} 0x{target:04X}", ln
    if mode == "rel":
        return f"{mnem} 0x{rel(b1, pc + ln):04X}", ln
    if mode == "imm":
        return f"{mnem}0x{b1:02X}", ln
    if mode == "dir":
        sep = "" if mnem.endswith(",") else " "
        return f"{mnem}{sep}0x{b1:02X}", ln
    if mode == "bit":
        sep = "" if mnem.endswith(",") or mnem.endswith("/") else " "
        return f"{mnem}{sep}0x{b1:02X}", ln
    if mode == "bit_C":
        return f"{mnem} 0x{b1:02X},C", ln
    if mode == "dir_A":
        return f"{mnem} 0x{b1:02X},A", ln
    if mode == "dir_imm":
        return f"{mnem} 0x{b1:02X},#0x{b2:02X}", ln
    if mode == "dir_dir":
        return f"{mnem} 0x{b2:02X},0x{b1:02X}", ln
    if mode == "dir_atR0":
        return f"{mnem} 0x{b1:02X},@R0", ln
    if mode == "dir_atR1":
        return f"{mnem} 0x{b1:02X},@R1", ln
    if mode == "fmt_dir":
        return mnem.format(dir=f"0x{b1:02X}"), ln
    if mode == "bit_rel":
        return f"{mnem} 0x{b1:02X},0x{rel(b2, pc + ln):04X}", ln
    if mode == "imm_rel":
        return f"{mnem}0x{b1:02X},0x{rel(b2, pc + ln):04X}", ln
    return mnem, ln

def disasm_range(data, start, end):
    pc = start
    out = []
    while pc < end and pc < len(data):
        text, ln = disasm_one(data, pc)
        raw = data[pc:pc+ln].hex()
        out.append(f"{pc:04X}: {raw:<8s} {text}")
        pc += ln
    return "\n".join(out)

def find_mov_dptr(data, target):
    hi, lo = (target >> 8) & 0xFF, target & 0xFF
    hits = []
    for i in range(len(data) - 2):
        if data[i] == 0x90 and data[i+1] == hi and data[i+2] == lo:
            hits.append(i)
    return hits

def find_lcall_ljmp(data, target):
    hi, lo = (target >> 8) & 0xFF, target & 0xFF
    hits = []
    for i in range(len(data) - 2):
        if data[i] in (0x12, 0x02) and data[i+1] == hi and data[i+2] == lo:
            hits.append((i, "LCALL" if data[i] == 0x12 else "LJMP"))
    return hits

if __name__ == "__main__":
    data = open("/home/sergio/tdh3_re/H3_250317.BIN", "rb").read()
    cmd = sys.argv[1]
    if cmd == "dis":
        s = int(sys.argv[2], 16)
        e = int(sys.argv[3], 16)
        print(disasm_range(data, s, e))
    elif cmd == "dptr":
        t = int(sys.argv[2], 16)
        print([hex(x) for x in find_mov_dptr(data, t)])
    elif cmd == "xref":
        t = int(sys.argv[2], 16)
        print([(hex(x), k) for x, k in find_lcall_ljmp(data, t)])
