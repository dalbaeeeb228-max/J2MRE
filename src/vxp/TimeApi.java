package vxp;

/**
 * vm_get_time, written from the MRE SDK contract (sdkinc/vmsys_sdk.h):
 *   typedef struct vm_time_t { VMINT year; VMINT mon; VMINT day; VMINT hour; VMINT min; VMINT sec; }
 *   VMINT vm_get_time(vm_time_t* time): 0 on success, -1 otherwise.
 * year is the full calendar year (2026, not 126); mon runs from 1 to 12; day from 1 to 31.
 * The civil-date conversion uses the days-from-civil algorithm (public domain).
 */
public final class TimeApi {
    /** Size of vm_time_t: six 32-bit fields. */
    public static final int STRUCT_SIZE = 24;

    private TimeApi() {}

    /**
     * Writes the current local time into the guest structure at p.
     * Returns 0 on success, -1 when p is NULL or the 24-byte structure is not mapped.
     */
    public static int getTime(RawMem mem, int p, long nowMs, int tzMinutes) {
        if (p == 0 || !mem.mapped(p, STRUCT_SIZE)) return -1;
        int[] c = civil(nowMs, tzMinutes);
        mem.w32(p, c[0]);       // year, full
        mem.w32(p + 4, c[1]);   // mon, 1..12
        mem.w32(p + 8, c[2]);   // day, 1..31
        mem.w32(p + 12, c[3]);  // hour, 0..23
        mem.w32(p + 16, c[4]);  // min, 0..59
        mem.w32(p + 20, c[5]);  // sec, 0..59
        return 0;
    }

    /** Returns {year, month 1..12, day 1..31, hour, minute, second} for the instant shifted by tzMinutes. */
    public static int[] civil(long nowMs, int tzMinutes) {
        long secs = floorDiv(nowMs, 1000L) + tzMinutes * 60L;
        long days = floorDiv(secs, 86400L);
        long sod = secs - days * 86400L;
        long z = days + 719468L;
        long era = floorDiv(z, 146097L);
        long doe = z - era * 146097L;
        long yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L;
        long y = yoe + era * 400L;
        long doy = doe - (365L * yoe + yoe / 4L - yoe / 100L);
        long mp = (5L * doy + 2L) / 153L;
        long d = doy - (153L * mp + 2L) / 5L + 1L;
        long m = mp < 10L ? mp + 3L : mp - 9L;
        if (m <= 2L) y++;
        return new int[] {
            (int) y, (int) m, (int) d,
            (int) (sod / 3600L), (int) ((sod % 3600L) / 60L), (int) (sod % 60L)
        };
    }

    static long floorDiv(long a, long b) {
        long q = a / b;
        if ((a % b != 0) && ((a < 0) != (b < 0))) q--;
        return q;
    }
}
