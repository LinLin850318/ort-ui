#!/usr/bin/env python3
"""Build a tiny bootable El Torito ISO9660 image for the PC pipeline test.

The boot image is a 512-byte BIOS boot sector that prints
``ORT-UI PC ISO OK`` through int 10h and halts, so the QEMU VNC frame is
non-black. No external ISO tooling is needed on the CI runner.

With ``--windows`` the ISO gets a Windows-like layout (SOURCES/INSTALL.WIM,
BOOTMGR) so the app's Windows detection can be exercised on-device without a
Microsoft image. ``--label`` sets the ISO9660 volume label.

Usage: make-pc-test-iso.py OUT.iso [--windows] [--label WIN11]
"""

import argparse
import struct

SECTOR = 2048

# 16-bit MBR: print the message at 0x7c11 through the BIOS, then halt.
BOOT_CODE = bytes([
    0xBE, 0x11, 0x7C,        # mov si, 0x7c11
    0xAC,                    # lodsb
    0x84, 0xC0,              # test al, al
    0x74, 0x06,              # jz halt
    0xB4, 0x0E,              # mov ah, 0x0e
    0xCD, 0x10,              # int 0x10
    0xEB, 0xF5,              # jmp lodsb
    0xF4,                    # halt: hlt
    0xEB, 0xFD,              # jmp halt
])
BOOT_MESSAGE = b"ORT-UI PC ISO OK"


def le16(value):
    return struct.pack("<H", value)


def both16(value):
    return le16(value) + struct.pack(">H", value)


def le32(value):
    return struct.pack("<I", value)


def both32(value):
    return le32(value) + struct.pack(">I", value)


def dir_record(name, lba, size, flags):
    length = 33 + len(name)
    if length % 2:
        length += 1
    record = bytearray(length)
    record[0] = length
    record[2:6] = le32(lba)
    record[10:14] = le32(size)
    record[25] = flags
    record[28:30] = le16(1)
    record[32] = len(name)
    record[33:33 + len(name)] = name
    return bytes(record)


def boot_image():
    image = bytearray(512)
    image[:len(BOOT_CODE)] = BOOT_CODE
    image[0x11:0x11 + len(BOOT_MESSAGE)] = BOOT_MESSAGE
    image[510] = 0x55
    image[511] = 0xAA
    return bytes(image).ljust(SECTOR, b"\x00")


def build(windows=False, label="ORTUI_PC"):
    pvd_lba, boot_record_lba, catalog_lba, boot_lba, root_lba = 16, 17, 18, 19, 20
    sources_lba = 21 if windows else None
    total = 22 if windows else 21

    pvd = bytearray(SECTOR)
    pvd[0] = 1
    pvd[1:6] = b"CD001"
    pvd[6] = 1
    pvd[40:72] = label.encode("ascii", "replace").ljust(32)
    pvd[80:88] = both32(total)
    pvd[120:124] = both16(1)
    pvd[124:128] = both16(1)
    pvd[128:132] = both16(SECTOR)
    pvd[132:140] = both32(0)
    root = dir_record(b"\x00", root_lba, SECTOR, 2)
    pvd[156:156 + len(root)] = root
    pvd[881] = 1

    boot_record = bytearray(SECTOR)
    boot_record[0] = 0
    boot_record[1:6] = b"CD001"
    boot_record[6] = 1
    boot_record[7:39] = b"EL TORITO SPECIFICATION".ljust(32, b"\x00")
    boot_record[71:75] = le32(catalog_lba)

    catalog = bytearray(SECTOR)
    validation = bytearray(32)
    validation[0] = 1                     # header id
    validation[1] = 0                     # x86
    validation[4:28] = b"ORT-UI PC TEST".ljust(24, b"\x00")
    words = struct.unpack("<16H", bytes(validation))
    validation[28:30] = le16((-sum(words)) & 0xFFFF)
    validation[30] = 0x55
    validation[31] = 0xAA
    entry = bytearray(32)
    entry[0] = 0x88                       # bootable
    entry[1] = 0                          # no emulation
    entry[2:4] = le16(0)                  # load segment 0 -> 0x7C0
    entry[6:8] = le16(1)                  # one 512-byte sector
    entry[8:12] = le32(boot_lba)
    catalog[0:32] = validation
    catalog[32:64] = entry

    root_dir = bytearray(SECTOR)
    dot = dir_record(b"\x00", root_lba, SECTOR, 2)
    dotdot = dir_record(b"\x01", root_lba, SECTOR, 2)
    root_dir[0:len(dot)] = dot
    root_dir[len(dot):len(dot) + len(dotdot)] = dotdot
    offset = len(dot) + len(dotdot)
    if windows:
        for name in (b"BOOTMGR;1", b"SETUP.EXE;1"):
            record = dir_record(name, boot_lba, 1, 0)
            root_dir[offset:offset + len(record)] = record
            offset += len(record)
        record = dir_record(b"SOURCES", sources_lba, SECTOR, 2)
        root_dir[offset:offset + len(record)] = record

    sources_dir = bytearray(SECTOR)
    dot = dir_record(b"\x00", sources_lba or 0, SECTOR, 2)
    dotdot = dir_record(b"\x01", root_lba, SECTOR, 2)
    sources_dir[0:len(dot)] = dot
    sources_dir[len(dot):len(dot) + len(dotdot)] = dotdot
    install = dir_record(b"INSTALL.WIM;1", boot_lba, 1, 0)
    sources_dir[len(dot) + len(dotdot):len(dot) + len(dotdot) + len(install)] = install

    image = bytearray(total * SECTOR)
    image[pvd_lba * SECTOR:(pvd_lba + 1) * SECTOR] = pvd
    image[boot_record_lba * SECTOR:(boot_record_lba + 1) * SECTOR] = boot_record
    image[catalog_lba * SECTOR:(catalog_lba + 1) * SECTOR] = catalog
    image[boot_lba * SECTOR:(boot_lba + 1) * SECTOR] = boot_image()
    image[root_lba * SECTOR:(root_lba + 1) * SECTOR] = root_dir
    if windows:
        image[sources_lba * SECTOR:(sources_lba + 1) * SECTOR] = sources_dir
    return bytes(image)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out")
    parser.add_argument("--windows", action="store_true", help="add SOURCES/INSTALL.WIM markers")
    parser.add_argument("--label", default="ORTUI_PC")
    args = parser.parse_args()
    data = build(windows=args.windows, label=args.label)
    with open(args.out, "wb") as f:
        f.write(data)
    print(f"wrote {args.out}: {len(data)} bytes, windows={args.windows}, label={args.label}")


if __name__ == "__main__":
    main()
