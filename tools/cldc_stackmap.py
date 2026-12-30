#!/usr/bin/env python3
"""Переводит препроверенные class-файлы (версия 52, StackMapTable) в формат CLDC 1.1 (версия 45.3, StackMap).

CLDC-препроверка хранит карты стека в атрибуте StackMap с тем же кодированием фреймов, что и StackMapTable.
Скрипт переименовывает Utf8-константу "StackMapTable" в "StackMap" и ставит версию 45.3. Код методов не меняется.
Использование: cldc_stackmap.py <каталог>
"""
import os
import struct
import sys


def convert(data):
    if data[0:4] != b'\xca\xfe\xba\xbe':
        raise SystemExit('not a class file')
    major = struct.unpack_from('>H', data, 6)[0]
    if major < 50:
        raise SystemExit('class version %d has no StackMapTable to convert' % major)
    cp_count = struct.unpack_from('>H', data, 8)[0]
    out = bytearray(data[:4])  # magic
    out += struct.pack('>HH', 3, 45)  # minor 3, major 45: CLDC 1.1 preverified class
    out += struct.pack('>H', cp_count)
    p = 10
    i = 1
    renamed = 0
    while i < cp_count:
        tag = data[p]
        if tag == 1:
            n = struct.unpack_from('>H', data, p + 1)[0]
            text = data[p + 3:p + 3 + n]
            if text == b'StackMapTable':
                out += bytes([1]) + struct.pack('>H', 8) + b'StackMap'
                renamed += 1
            else:
                out += data[p:p + 3 + n]
            p += 3 + n
            i += 1
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
            out += data[p:p + 5]
            p += 5
            i += 1
        elif tag in (5, 6):
            out += data[p:p + 9]
            p += 9
            i += 2
        elif tag in (7, 8, 16, 19, 20):
            out += data[p:p + 3]
            p += 3
            i += 1
        elif tag == 15:
            out += data[p:p + 4]
            p += 4
            i += 1
        else:
            raise SystemExit('bad constant tag %d' % tag)
    out += data[p:]
    if renamed > 1:
        raise SystemExit('more than one StackMapTable name: %d' % renamed)
    return bytes(out)


def main(root):
    n = 0
    for d, _, fs in os.walk(root):
        for f in fs:
            if f.endswith('.class'):
                path = os.path.join(d, f)
                data = open(path, 'rb').read()
                if struct.unpack_from('>H', data, 6)[0] >= 50:
                    open(path, 'wb').write(convert(data))
                    n += 1
    print('converted %d classes to CLDC 45.3 with StackMap frames' % n)


if __name__ == '__main__':
    main(sys.argv[1])
