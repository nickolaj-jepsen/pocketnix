// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.terminal;

import java.util.Base64;

/**
 * The Kitty graphics protocol (APC G), as far as a guest's image previews need it: images sent in the escape codes
 * themselves, in a format the phone decodes (f=100), shown at once. Files or shared memory a guest names are never read,
 * and nothing is kept for a later placement. An `a` left out means transmit-only, by the protocol, so it shows nothing.
 * <p>
 * Replies follow the protocol: only to a message that names an image id, and as its `q` key allows.
 */
final class KittyGraphics {

    /** The longest one message may be. The protocol's own chunks are 4 KiB, and encoders that don't chunk send one image. */
    static final int MAX_MESSAGE_CHARS = 1024 * 1024;

    /** The most base64 one image may gather over its messages; a guest chooses how many it sends. */
    static final int MAX_IMAGE_CHARS = 64 * 1024 * 1024;

    /** What a complete message asks of the terminal. */
    static final class Result {
        /** A reply for the program, whole, or null. */
        final String reply;
        /** An encoded image to show at the cursor, or null. */
        final byte[] image;
        /** The cells it fills, 0 for its natural size in that direction. */
        final int columns, rows;

        Result(String reply, byte[] image, int columns, int rows) {
            this.reply = reply;
            this.image = image;
            this.columns = columns;
            this.rows = rows;
        }
    }

    private static final Result NOTHING = new Result(null, null, 0, 0);

    /** What's agreed by a chain's first message, which later ones only add data to. */
    private static final class Chain {
        final Keys keys;
        final boolean refused;
        final StringBuilder data = new StringBuilder();

        Chain(Keys keys, boolean refused) {
            this.keys = keys;
            this.refused = refused;
        }
    }

    private static final class Keys {
        char action = 't';
        int format = 32;
        char medium = 'd';
        int columns, rows, quiet, id, number;
        boolean more;
    }

    private Chain mChain;

    /** Drops a chain under way. */
    void reset() {
        mChain = null;
    }

    /**
     * Takes one whole APC string, starting with its `G`.
     *
     * @return what to do, with nothing for a chain that isn't finished
     */
    Result onMessage(CharSequence message) {
        int split = indexOf(message, ';');
        CharSequence keyText = message.subSequence(1, split < 0 ? message.length() : split);
        CharSequence payload = split < 0 ? "" : message.subSequence(split + 1, message.length());
        Keys keys = parseKeys(keyText);

        if (mChain != null) {
            Chain chain = mChain;
            if (!chain.refused && chain.data.length() + payload.length() <= MAX_IMAGE_CHARS) {
                chain.data.append(payload);
            } else if (!chain.refused) {
                mChain = new Chain(chain.keys, true);
            }
            if (keys.more) return NOTHING;
            Chain done = mChain;
            mChain = null;
            return done.refused ? error(done.keys, "EFBIG:image too large") : show(done);
        }

        switch (keys.action) {
            case 'T':
                break;
            case 'q':
                return query(keys);
            case 't':
                // There's no store, so a later placement finds nothing: say so to whoever would use one.
                return keys.more ? chainRefused(keys) : error(keys, "ENOTSUP:images are shown at once or not at all");
            case 'p':
                return error(keys, "ENOENT:no stored images");
            default:
                return NOTHING;
        }

        if (keys.medium != 'd') {
            return keys.more ? chainRefused(keys) : error(keys, "ENOTSUP:only direct transmission");
        }
        if (keys.format != 100) {
            return keys.more ? chainRefused(keys) : error(keys, "ENOTSUP:only PNG");
        }
        Chain chain = new Chain(keys, payload.length() > MAX_IMAGE_CHARS);
        if (!chain.refused) chain.data.append(payload);
        if (keys.more) {
            mChain = chain;
            return NOTHING;
        }
        return chain.refused ? error(keys, "EFBIG:image too large") : show(chain);
    }

    private Result chainRefused(Keys keys) {
        mChain = new Chain(keys, true);
        return NOTHING;
    }

    private Result query(Keys keys) {
        if (keys.medium != 'd') return error(keys, "ENOTSUP:only direct transmission");
        if (keys.format != 100) return error(keys, "ENOTSUP:only PNG");
        return ok(keys);
    }

    private Result show(Chain chain) {
        byte[] image;
        try {
            image = Base64.getDecoder().decode(chain.data.toString());
        } catch (IllegalArgumentException e) {
            return error(chain.keys, "EBADPNG:bad base64");
        }
        if (image.length == 0) return error(chain.keys, "ENODATA:no image");
        return new Result(okReply(chain.keys), image, chain.keys.columns, chain.keys.rows);
    }

    private Result ok(Keys keys) {
        return new Result(okReply(keys), null, 0, 0);
    }

    private String okReply(Keys keys) {
        return keys.id > 0 && keys.quiet == 0 ? reply(keys, "OK") : null;
    }

    private Result error(Keys keys, String text) {
        return keys.id > 0 && keys.quiet < 2 ? new Result(reply(keys, text), null, 0, 0) : NOTHING;
    }

    private String reply(Keys keys, String text) {
        String number = keys.number > 0 ? ",I=" + keys.number : "";
        return "\033_Gi=" + keys.id + number + ";" + text + "\033\\";
    }

    private static int indexOf(CharSequence s, char c) {
        for (int i = 0, n = s.length(); i < n; i++) if (s.charAt(i) == c) return i;
        return -1;
    }

    private static Keys parseKeys(CharSequence text) {
        Keys keys = new Keys();
        int start = 0;
        int n = text.length();
        while (start < n) {
            int end = start;
            while (end < n && text.charAt(end) != ',') end++;
            if (end - start >= 3 && text.charAt(start + 1) == '=') {
                char key = text.charAt(start);
                char first = text.charAt(start + 2);
                switch (key) {
                    case 'a':
                        keys.action = first;
                        break;
                    case 't':
                        keys.medium = first;
                        break;
                    case 'f':
                        keys.format = number(text, start + 2, end);
                        break;
                    case 'c':
                        keys.columns = number(text, start + 2, end);
                        break;
                    case 'r':
                        keys.rows = number(text, start + 2, end);
                        break;
                    case 'q':
                        keys.quiet = number(text, start + 2, end);
                        break;
                    case 'i':
                        keys.id = number(text, start + 2, end);
                        break;
                    case 'I':
                        keys.number = number(text, start + 2, end);
                        break;
                    case 'm':
                        keys.more = first == '1';
                        break;
                    default:
                        break;
                }
            }
            start = end + 1;
        }
        return keys;
    }

    /** The decimal at [start, end), 0 if it isn't one, and capped: a cell count the guest chose ends up in multiplications. */
    private static int number(CharSequence text, int start, int end) {
        int value = 0;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') return 0;
            value = Math.min(value * 10 + (c - '0'), 100_000_000);
        }
        return value;
    }
}
