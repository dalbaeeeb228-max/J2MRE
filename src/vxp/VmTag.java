package vxp;

/**
 * Reads application tags from a VXP package, following the layout used by the MRE SDK file reader
 * (engine/framework/vmgettag.c, vm_get_tag_init_internal and vm_get_vm_tag_from_rom):
 *   - the last 12 bytes hold a 32-bit offset of the tag table (little-endian), counted from the file start;
 *   - the tag table runs from that offset to the end of the file as records {int id, int len, len bytes};
 *   - byte [end-8] selects the certificate header: 1 = MRECertHead_Ex (144 bytes), otherwise MRECertHead (80);
 *   - the 6 bytes "\xB4VDE10" sit cert_size + 6 bytes before the end; their absence means the package is invalid;
 *   - the table ends at the first record with id 0 (VM_CE_INFO_END), or when the records run out.
 * Return codes are the SDK constants (vmgettag_sdk.h): TRUE 1, ERROR 0, INSUFFICIENT_BUF -1, NULL_BUF -2,
 * NOT_FOUND -3, FILE_ERROR -4.
 */
final class VmTag {
    static final int TRUE = 1, ERROR = 0, INSUFFICIENT_BUF = -1, NOT_FOUND = -3, FILE_ERROR = -4;
    static final int CERT_HEAD = 80, CERT_HEAD_EX = 144;
    static final byte[] MARKER = {(byte) 0xB4, 'V', 'D', 'E', '1', '0'};

    /** Result of a lookup: status is TRUE with value set, or a negative/zero code. */
    static final class Result {
        final int status;
        final byte[] value;
        Result(int status, byte[] value) { this.status = status; this.value = value; }
    }

    private VmTag() {}

    static Result find(byte[] pkg, int tag) {
        if (pkg == null || pkg.length < 12 + 8) return new Result(FILE_ERROR, null);
        int len = pkg.length;
        int off = le32(pkg, len - 12);
        if (off < 0 || off >= len || len - off < 8) return new Result(FILE_ERROR, null);
        int cert = (pkg[len - 8] == 1) ? CERT_HEAD_EX : CERT_HEAD;
        int markerAt = len - (cert + 6);
        if (markerAt < off || !regionEquals(pkg, markerAt, MARKER)) return new Result(FILE_ERROR, null);
        int end = len - cert - 6;          // the table ends where the certificate block starts
        int p = off;
        while (p + 8 <= end) {
            int id = le32(pkg, p);
            int tlen = le32(pkg, p + 4);
            p += 8;
            if (tlen < 0 || p + tlen > end) return new Result(ERROR, null);
            if (id == 0) break;            // VM_CE_INFO_END
            if (id == tag) {
                byte[] v = new byte[tlen];
                System.arraycopy(pkg, p, v, 0, tlen);
                return new Result(TRUE, v);
            }
            p += tlen;
        }
        return new Result(NOT_FOUND, null);
    }

    static int le32(byte[] d, int p) {
        return (d[p] & 255) | ((d[p + 1] & 255) << 8) | ((d[p + 2] & 255) << 16) | ((d[p + 3] & 255) << 24);
    }

    static boolean regionEquals(byte[] d, int p, byte[] want) {
        if (p < 0 || p + want.length > d.length) return false;
        for (int i = 0; i < want.length; i++) if (d[p + i] != want[i]) return false;
        return true;
    }
}
