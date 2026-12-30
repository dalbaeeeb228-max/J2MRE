#!/usr/bin/env python3
"""Converts preverified classes (version 52, compressed StackMapTable) to CLDC 1.1 (version 45.3, StackMap).

CLDC StackMap attribute: u2 count; per entry: u2 absolute pc, u2 locals count, verification types,
u2 stack count, verification types. Every frame is written in full, with absolute offsets.
Verification type tags: 0 top, 1 int, 2 float, 3 double, 4 long, 5 null, 6 uninitializedThis,
7 object (u2 class index), 8 uninitialized (u2 pc of the new instruction).

Usage:
  cldc_stackmap.py --version-only <dir>   set version 45.3 without frames (input to ProGuard)
  cldc_stackmap.py <dir>                  convert StackMapTable to StackMap and set version 45.3
  cldc_stackmap.py --back <in.jar-dir> <out-dir>   self-test: StackMap back to full-frame StackMapTable
"""
import os
import struct
import sys

TOP, INT, FLOAT, DOUBLE, LONG, NULL, UNINIT_THIS, OBJECT, UNINIT = range(9)
SIMPLE = {'top': 0, 'int': 1, 'float': 2, 'double': 3, 'long': 4, 'null': 5, 'uninitThis': 6}
SIMPLE_NAMES = {v: k for k, v in SIMPLE.items()}


class Reader:
    def __init__(self, b, p=0):
        self.b, self.p = b, p

    def u1(self):
        v = self.b[self.p]
        self.p += 1
        return v

    def u2(self):
        v = struct.unpack_from('>H', self.b, self.p)[0]
        self.p += 2
        return v

    def u4(self):
        v = struct.unpack_from('>I', self.b, self.p)[0]
        self.p += 4
        return v

    def raw(self, n):
        v = self.b[self.p:self.p + n]
        self.p += n
        return v


class ConstantPool:
    def __init__(self):
        self.entries = [None]   # index 0 unused; long/double take two slots (second is None)
        self.raw = []

    def add(self, raw_entry, slots=1):
        idx = len(self.entries)
        self.entries.append(raw_entry)
        if slots == 2:
            self.entries.append(None)
        return idx

    def utf8(self, idx):
        e = self.entries[idx]
        n = struct.unpack_from('>H', e, 1)[0]
        return e[3:3 + n].decode('utf-8', 'replace')

    def class_name(self, idx):
        return self.utf8(struct.unpack_from('>H', self.entries[idx], 1)[0])

    def find_utf8(self, text):
        data = text.encode('utf-8')
        for i, e in enumerate(self.entries):
            if e is not None and e[0] == 1 and e[3:] == data:
                return i
        return None

    def find_class(self, name):
        target = self.find_utf8(name)
        if target is None:
            return None
        for i, e in enumerate(self.entries):
            if e is not None and e[0] == 7 and struct.unpack_from('>H', e, 1)[0] == target:
                return i
        return None

    def utf8_index(self, text):
        i = self.find_utf8(text)
        if i is None:
            data = text.encode('utf-8')
            i = self.add(bytes([1]) + struct.pack('>H', len(data)) + data)
        return i

    def class_index(self, name):
        i = self.find_class(name)
        if i is None:
            u = self.utf8_index(name)
            i = self.add(bytes([7]) + struct.pack('>H', u))
        return i

    def serialize(self):
        out = bytearray(struct.pack('>H', len(self.entries)))
        for e in self.entries[1:]:
            if e is not None:
                out += e
        return bytes(out)


def parse_cp(r, cp):
    count = r.u2()
    i = 1
    while i < count:
        start = r.p
        tag = r.u1()
        if tag == 1:
            n = r.u2()
            r.p += n
            slots = 1
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
            r.p += 4
            slots = 1
        elif tag in (5, 6):
            r.p += 8
            slots = 2
        elif tag in (7, 8, 16, 19, 20):
            r.p += 2
            slots = 1
        elif tag == 15:
            r.p += 3
            slots = 1
        else:
            raise SystemExit('bad constant tag %d' % tag)
        cp.add(r.b[start:r.p], slots)
        i += slots
    return count


def parse_attrs(r):
    n = r.u2()
    out = []
    for _ in range(n):
        name = r.u2()
        ln = r.u4()
        out.append((name, r.raw(ln)))
    return out


def write_attrs(attrs):
    out = bytearray(struct.pack('>H', len(attrs)))
    for name, body in attrs:
        out += struct.pack('>HI', name, len(body)) + body
    return bytes(out)


def descriptor_locals(cp, desc):
    """Verification types of the method parameters, in order."""
    out = []
    i = 1
    while desc[i] != ')':
        c = desc[i]
        if c in 'BCISZ':
            out.append(('int',)); i += 1
        elif c == 'F':
            out.append(('float',)); i += 1
        elif c == 'D':
            out.append(('double',)); i += 1
        elif c == 'J':
            out.append(('long',)); i += 1
        elif c == 'L':
            j = desc.index(';', i)
            out.append(('obj', cp.class_index(desc[i + 1:j]))); i = j + 1
        elif c == '[':
            j = i
            while desc[j] == '[':
                j += 1
            if desc[j] == 'L':
                j = desc.index(';', j)
            name = desc[i:j + 1]
            out.append(('obj', cp.class_index(name))); i = j + 1
        else:
            raise SystemExit('bad descriptor ' + desc)
    return out


def read_vt(r):
    tag = r.u1()
    if tag == 7:
        return ('obj', r.u2())
    if tag == 8:
        return ('uninit', r.u2())
    if tag in SIMPLE_NAMES:
        return (SIMPLE_NAMES[tag],)
    raise SystemExit('bad verification tag %d' % tag)


def encode_vt(vt):
    if vt[0] == 'obj':
        return bytes([7]) + struct.pack('>H', vt[1])
    if vt[0] == 'uninit':
        return bytes([8]) + struct.pack('>H', vt[1])
    return bytes([SIMPLE[vt[0]]])


def decode_frames(body, init_locals):
    """Expands a StackMapTable body into full frames: list of (pc, locals, stack)."""
    r = Reader(body)
    n = r.u2()
    frames = []
    prev_locals = list(init_locals)
    prev_pc = -1
    for _ in range(n):
        ft = r.u1()
        if ft <= 63:
            pc = prev_pc + ft + 1
            locals_, stack = prev_locals, []
        elif ft <= 127:
            pc = prev_pc + (ft - 64) + 1
            locals_, stack = prev_locals, [read_vt(r)]
        elif ft == 247:
            pc = prev_pc + r.u2() + 1
            locals_, stack = prev_locals, [read_vt(r)]
        elif 248 <= ft <= 250:
            k = 251 - ft
            pc = prev_pc + r.u2() + 1
            locals_, stack = prev_locals[:len(prev_locals) - k], []
        elif ft == 251:
            pc = prev_pc + r.u2() + 1
            locals_, stack = prev_locals, []
        elif 252 <= ft <= 254:
            pc = prev_pc + r.u2() + 1
            added = [read_vt(r) for _ in range(ft - 251)]
            locals_, stack = prev_locals + added, []
        elif ft == 255:
            pc = prev_pc + r.u2() + 1
            locals_ = [read_vt(r) for _ in range(r.u2())]
            stack = [read_vt(r) for _ in range(r.u2())]
        else:
            raise SystemExit('bad frame type %d' % ft)
        frames.append((pc, locals_, stack))
        prev_locals, prev_pc = locals_, pc
    return frames


def decode_cldc(body):
    r = Reader(body)
    frames = []
    for _ in range(r.u2()):
        pc = r.u2()
        locals_ = [read_vt(r) for _ in range(r.u2())]
        stack = [read_vt(r) for _ in range(r.u2())]
        frames.append((pc, locals_, stack))
    return frames


def encode_cldc(frames):
    out = bytearray(struct.pack('>H', len(frames)))
    for pc, locals_, stack in frames:
        out += struct.pack('>HH', pc, len(locals_))
        for vt in locals_:
            out += encode_vt(vt)
        out += struct.pack('>H', len(stack))
        for vt in stack:
            out += encode_vt(vt)
    return bytes(out)


def encode_full_stackmaptable(frames):
    """Self-test encoding: every frame as full_frame (255) with delta offsets."""
    out = bytearray(struct.pack('>H', len(frames)))
    prev = -1
    for pc, locals_, stack in frames:
        out += bytes([255]) + struct.pack('>H', pc - prev - 1)
        out += struct.pack('>H', len(locals_))
        for vt in locals_:
            out += encode_vt(vt)
        out += struct.pack('>H', len(stack))
        for vt in stack:
            out += encode_vt(vt)
        prev = pc
    return bytes(out)


def convert_code(cp, body, init_locals, stackmap_name, to_back):
    r = Reader(body)
    max_stack = r.u2()
    max_locals = r.u2()
    code_len = r.u4()
    code = r.raw(code_len)
    exc = r.raw(2 + 8 * struct.unpack_from('>H', body, r.p)[0])
    attrs = parse_attrs(r)
    new_attrs = []
    for name, sub in attrs:
        aname = cp.utf8(name)
        if aname == 'StackMapTable' and not to_back:
            frames = decode_frames(sub, init_locals)
            new_attrs.append((stackmap_name, encode_cldc(frames)))
        elif aname == 'StackMap' and to_back:
            frames = decode_cldc(sub)
            new_attrs.append((cp.utf8_index('StackMapTable'), encode_full_stackmaptable(frames)))
        else:
            new_attrs.append((name, sub))
    return (struct.pack('>HHI', max_stack, max_locals, code_len) + code + exc + write_attrs(new_attrs))


def convert_class(data, to_back=False, version_only=False):
    if data[0:4] != b'\xca\xfe\xba\xbe':
        raise SystemExit('not a class file')
    major = struct.unpack_from('>H', data, 6)[0]
    if version_only:
        out = bytearray(data)
        out[4:8] = struct.pack('>HH', 3, 45)
        return bytes(out)
    cp = ConstantPool()
    r = Reader(data, 8)
    parse_cp(r, cp)
    access = r.u2()
    this_idx = r.u2()
    super_idx = r.u2()
    n_if = r.u2()
    ifaces = r.raw(2 * n_if)
    this_name = cp.class_name(this_idx)
    fields_start = r.p
    n_fields = r.u2()
    for _ in range(n_fields):
        r.raw(6)
        parse_attrs(r)
    fields_raw = data[fields_start:r.p]
    n_methods = r.u2()
    methods = []
    for _ in range(n_methods):
        m_access = r.u2()
        m_name = r.u2()
        m_desc = r.u2()
        m_attrs = parse_attrs(r)
        methods.append((m_access, m_name, m_desc, m_attrs))
    class_attrs_start = r.p
    class_attrs = parse_attrs(r)
    stackmap_name = cp.utf8_index('StackMap') if not to_back else None
    out_methods = bytearray(struct.pack('>H', n_methods))
    for m_access, m_name, m_desc, m_attrs in methods:
        name = cp.utf8(m_name)
        desc = cp.utf8(m_desc)
        new_attrs = []
        for aname, abody in m_attrs:
            if cp.utf8(aname) == 'Code':
                init = []
                if not (m_access & 0x0008):
                    if name == '<init>' and this_name != 'java/lang/Object':
                        init.append(('uninitThis',))
                    else:
                        init.append(('obj', this_idx_class(cp, this_idx)))
                init += descriptor_locals(cp, desc)
                abody = convert_code(cp, abody, init, stackmap_name, to_back)
            new_attrs.append((aname, abody))
        out_methods += struct.pack('>HHH', m_access, m_name, m_desc) + write_attrs(new_attrs)
    out_class_attrs = write_attrs(class_attrs)
    cp_bytes = cp.serialize()
    head = bytearray(data[0:4])
    if to_back:
        head += struct.pack('>HH', 0, 52)
    else:
        head += struct.pack('>HH', 3, 45)
    body = bytearray()
    body += struct.pack('>HHH', access, this_idx, super_idx)
    body += struct.pack('>H', n_if) + ifaces
    body += fields_raw
    body += out_methods
    body += out_class_attrs
    return bytes(head) + cp_bytes + bytes(body)


def this_idx_class(cp, this_idx):
    return this_idx


def process_dir(root, mode):
    n = 0
    for d, _, fs in os.walk(root):
        for f in fs:
            if not f.endswith('.class'):
                continue
            path = os.path.join(d, f)
            data = open(path, 'rb').read()
            major = struct.unpack_from('>H', data, 6)[0]
            if mode == 'version-only':
                new = convert_class(data, version_only=True)
            elif mode == 'back':
                if major != 45:
                    continue
                new = convert_class(data, to_back=True)
            else:
                if major < 50:
                    raise SystemExit('%s: version %d, preverify first' % (path, major))
                new = convert_class(data)
            open(path, 'wb').write(new)
            n += 1
    print('%s: %d classes' % (mode, n))


if __name__ == '__main__':
    args = sys.argv[1:]
    if args[:1] == ['--version-only']:
        process_dir(args[1], 'version-only')
    elif args[:1] == ['--back']:
        process_dir(args[1], 'back')
    else:
        process_dir(args[0], 'convert')
