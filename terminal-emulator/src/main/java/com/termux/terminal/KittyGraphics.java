// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.terminal;

import java.util.Base64;

/**
 * The Kitty graphics protocol (APC G), as far as a guest's image previews need it: images sent in the escape codes
 * themselves, in a format the phone decodes (f=100), shown at once. Files or shared memory a guest names are never read,
 * and nothing is kept for a later placement or for deleting. An `a` left out means transmit-only, by the protocol, so it
 * shows nothing.
 * <p>
 * Replies follow the protocol: only to a message that names an image, and as its `q` key allows.
 */
final class KittyGraphics {

    /** The longest one message may be. The protocol's own chunks are 4 KiB, and encoders that don't chunk send one image. */
    static final int MAX_MESSAGE_CHARS = 1024 * 1024;

    /** The most base64 one image may gather over its messages; a guest chooses how many it sends. */
    static final int MAX_IMAGE_CHARS = TerminalBitmap.MAX_ENCODED_IMAGE_CHARS;

    private static final long MAX_ID = 4294967295L;

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    /** What a complete message asks of the terminal. */
    static final class Result {
        /** A reply for the program, whole, or null. */
        final String reply;
        /** An encoded image to show at the cursor, or null. */
        final byte[] image;
        /** The cells it fills, 0 for its natural size in that direction. */
        final int columns, rows;
        /** Whether the cursor stays where it is (`C=1`). */
        final boolean cursorStays;
        /** The reply to send instead if the image can't be shown, or null. */
        final String notShownReply;

        Result(String reply) {
            this(reply, null, 0, 0, false, null);
        }

        Result(String reply, byte[] image, int columns, int rows, boolean cursorStays, String notShownReply) {
            this.reply = reply;
            this.image = image;
            this.columns = columns;
            this.rows = rows;
            this.cursorStays = cursorStays;
            this.notShownReply = notShownReply;
        }
    }

    private static final Result NOTHING = new Result(null);

    /** What's agreed by a chain's first message, which later ones add data to, and may change `q` in. */
    private static final class Chain {
        final Keys keys;
        /** The error it'll end in, or null. */
        String refusal;
        StringBuilder data = new StringBuilder();

        Chain(Keys keys, String refusal) {
            this.keys = keys;
            this.refusal = refusal;
        }

        void add(CharSequence payload) {
            if (refusal != null) return;
            if (data.length() + payload.length() > MAX_IMAGE_CHARS) {
                refusal = "EFBIG:image too large";
                data = null;
            } else {
                data.append(payload);
            }
        }
    }

    private static final class Keys {
        char action = 't';
        int format = 32;
        char medium = 'd';
        /** The action a feature query asks about, or 0. */
        char queried;
        int columns, rows, quiet;
        long id, number, placement;
        boolean more, quietGiven, compressed, cursorStays;
    }

    private Chain mChain;
    private long mNextId = 1;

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

        // By the protocol this is no part of a chain under way, whatever comes on either side of it.
        if (keys.action == 'q' && keys.queried != 0) return featureQuery(keys);

        if (mChain != null) {
            Chain chain = mChain;
            if (keys.quietGiven) chain.keys.quiet = keys.quiet;
            chain.add(payload);
            if (keys.more) return NOTHING;
            mChain = null;
            return finish(chain);
        }

        String refusal;
        switch (keys.action) {
            case 'T':
            case 'q':
                refusal = whyNot(keys);
                break;
            case 't':
                // There's no store, so a later placement finds nothing: say so to whoever would use one.
                refusal = "ENOTSUP:images are shown at once or not at all";
                break;
            case 'p':
                return error(keys, "ENOENT:no stored images");
            default:
                return NOTHING;
        }
        if (keys.id > 0 && keys.number > 0) refusal = "EINVAL:an image has an id or a number, not both";
        // A number is what a program uses that can't know which ids are free: it's told the new image's.
        if (keys.action != 'q' && keys.id == 0 && keys.number > 0) keys.id = mNextId++;

        Chain chain = new Chain(keys, refusal);
        chain.add(payload);
        if (keys.more) {
            mChain = chain;
            return NOTHING;
        }
        return finish(chain);
    }

    private static String whyNot(Keys keys) {
        if (keys.medium != 'd') return "ENOTSUP:only direct transmission";
        if (keys.compressed) return "ENOTSUP:no compression";
        if (keys.format != 100) return "ENOTSUP:only PNG";
        return null;
    }

    /** Says which of the keys asked about this terminal has for the action, never with what's default or names an image. */
    private Result featureQuery(Keys keys) {
        if (keys.id == 0 || keys.quiet > 0) return NOTHING;
        StringBuilder supported = new StringBuilder("i=").append(keys.id);
        if (keys.queried == 'T' || keys.queried == 'q') {
            supported.append(",e=").append(keys.queried);
            if (keys.format == 100) supported.append(",f=100");
        }
        if (keys.queried == 'T') {
            if (keys.columns > 0) supported.append(",c=").append(keys.columns);
            if (keys.rows > 0) supported.append(",r=").append(keys.rows);
            if (keys.cursorStays) supported.append(",C=1");
        }
        return new Result(wrap(supported.toString(), "OK"));
    }

    private Result finish(Chain chain) {
        Keys keys = chain.keys;
        if (chain.refusal != null) return error(keys, chain.refusal);
        byte[] image;
        try {
            image = Base64.getDecoder().decode(chain.data.toString());
        } catch (IllegalArgumentException e) {
            return error(keys, "EBADPNG:bad base64");
        }
        if (image.length == 0) return error(keys, "ENODATA:no image");
        if (keys.action == 'q') return isPng(image) ? new Result(okReply(keys)) : error(keys, "EBADPNG:not a PNG");
        return new Result(okReply(keys), image, keys.columns, keys.rows, keys.cursorStays, errorReply(keys, "EBADPNG:can't show this image"));
    }

    private static boolean isPng(byte[] image) {
        if (image.length < PNG_SIGNATURE.length) return false;
        for (int i = 0; i < PNG_SIGNATURE.length; i++) if (image[i] != PNG_SIGNATURE[i]) return false;
        return true;
    }

    private static String okReply(Keys keys) {
        return keys.quiet == 0 ? reply(keys, "OK") : null;
    }

    private static Result error(Keys keys, String text) {
        String reply = errorReply(keys, text);
        return reply == null ? NOTHING : new Result(reply);
    }

    private static String errorReply(Keys keys, String text) {
        return keys.quiet < 2 ? reply(keys, text) : null;
    }

    /** What the message named, and [text]; null if it named no image. */
    private static String reply(Keys keys, String text) {
        if (keys.id == 0 && keys.number == 0) return null;
        StringBuilder named = new StringBuilder();
        if (keys.id > 0) {
            named.append("i=").append(keys.id);
            // One with no id can't have a placement id, by the protocol.
            if (keys.placement > 0) named.append(",p=").append(keys.placement);
        }
        if (keys.number > 0) {
            if (named.length() > 0) named.append(',');
            named.append("I=").append(keys.number);
        }
        return wrap(named.toString(), text);
    }

    private static String wrap(String named, String text) {
        return "\033_G" + named + ";" + text + "\033\\";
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
                    case 'e':
                        keys.queried = first;
                        break;
                    case 'o':
                        keys.compressed = true;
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
                    case 'C':
                        keys.cursorStays = number(text, start + 2, end) == 1;
                        break;
                    case 'q':
                        keys.quiet = number(text, start + 2, end);
                        keys.quietGiven = true;
                        break;
                    case 'i':
                        keys.id = id(text, start + 2, end);
                        break;
                    case 'I':
                        keys.number = id(text, start + 2, end);
                        break;
                    case 'p':
                        keys.placement = id(text, start + 2, end);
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

    /** An id, a number or a placement id at [start, end): uncapped up to the protocol's 32 bits, as a reply echoes it. 0 if it's not one. */
    private static long id(CharSequence text, int start, int end) {
        long value = 0;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') return 0;
            value = value * 10 + (c - '0');
            if (value > MAX_ID) return 0;
        }
        return value;
    }
}
