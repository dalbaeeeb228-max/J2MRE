package mre;

/**
 * Key translation for keypad phones, free of lcdui so the host tests can check it.
 * Game actions (MIDP Canvas constants) become the MRE runtime codes: UP -1, DOWN -2, LEFT -3, RIGHT -4, FIRE -5.
 * Digits, '*' and '#' keep their phone codes (ASCII). The soft keys are -6 (left) and -7 (right) on
 * Samsung and Nokia; Motorola reports -21 and -22 for the same keys, which are mapped to -6 and -7.
 */
public final class KeyCodes {
    // MIDP Canvas.getGameAction values
    static final int GA_LEFT = 2, GA_UP = 1, GA_RIGHT = 5, GA_DOWN = 6, GA_FIRE = 8;

    private KeyCodes() { }

    /** Key schemes: 0 default, 1 digits as arrows (2/4/6/8 and 5 act as up/left/right/down/fire), 2 soft keys swapped. */
    /** The user's own key map (phone code to game code) wins over everything else. */
    public static int map(int code, int gameAction, int scheme, java.util.Hashtable remap) {
        if (remap != null) {
            Integer t = (Integer) remap.get(new Integer(code));
            if (t != null) return t.intValue();
        }
        return map(code, gameAction, scheme);
    }

    public static int map(int code, int gameAction, int scheme) {
        int m = map(code, gameAction);
        if (scheme == 1) {
            switch (code) {
                case '2': return -1;
                case '8': return -2;
                case '4': return -3;
                case '6': return -4;
                case '5': return -5;
                default: break;
            }
        } else if (scheme == 2) {
            if (m == -6) return -7;
            if (m == -7) return -6;
        }
        return m;
    }

    public static int map(int code, int gameAction) {
        switch (gameAction) {
            case GA_UP: return -1;
            case GA_DOWN: return -2;
            case GA_LEFT: return -3;
            case GA_RIGHT: return -4;
            case GA_FIRE: return -5;
            default: break;
        }
        if (code == -21) return -6;
        if (code == -22) return -7;
        return code;
    }
}
