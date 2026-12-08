package io.github.wristscreen.shared;

import java.io.DataInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Length-prefixed RFCOMM payloads: encoded mirror images, legacy JPEG cards, or UTF-8 study text. */
public final class Wire {
    public static final java.util.UUID UUID =
            java.util.UUID.fromString("deff0234-cff9-48a2-b971-c182bda7cd89");
    public static final int MAX_FRAME_BYTES = 512 * 1024;
    public static final int MAX_TEXT_CODE_POINTS = 2000;
    private static final int TEXT_MAGIC = 0x57535431; // WST1: versioned text payload
    private static final int SCROLL_MAGIC = 0x57535331; // WSS1: phone-to-watch page movement
    // v2 uses a two-byte action mask and one flag byte on text packets. Only a peer that
    // explicitly acknowledges save support can receive these new payload types.
    private static final int TEXT_MAGIC_V2 = 0x57535432; // WST2
    private static final int SCROLL_MAGIC_V2 = 0x57535332; // WSS2
    private static final int TEXT_MAGIC_V3 = 0x57535433;
    private static final int REVIEW_REQUEST = 0x57535251;
    private static final int REVIEW_PAGE = 0x57534c31;
    private static final int SESSION_HEADER = 20;
    public static final int EVENT_NONE = 0, EVENT_SAVED = 1, EVENT_UNDO = 2;
    public static final int LIST_PENDING = 1, LIST_DIFFICULT = 2, PAGE_SIZE = 5;
    private static final int SAVED = 1;
    private static final int TEXT_HEADER = 4 + 8 + 1;

    // A private JPEG APP15 segment is skipped by existing JPEG decoders. Mirrored images never
    // carry this application marker. Messages back to the phone are enabled only in Anki study.
    private static final int FRAME_MAGIC = 0x57534344;   // WSCD
    private static final int INPUT_MAGIC = 0x57534931;   // WSI1
    private static final int MARKER_BYTES = 18;
    // A 1.7 watch advertises support with an ACK on this reserved token before its first
    // native text side's actual ACK. A 1.6 phone simply ignores the unmatched token.
    public static final long UNDO_CAPABILITY_TOKEN = Long.MAX_VALUE;
    public static final int UNDO_QUESTION_MASK = 1 | (1 << StudyKeys.UNDO);
    public static final long SAVE_CAPABILITY_TOKEN = Long.MAX_VALUE - 1;
    public static final int SAVE = StudyKeys.SAVE;
    public static final int SAVE_QUESTION_MASK = UNDO_QUESTION_MASK | (1 << SAVE);
    public static final long HISTORY_CAPABILITY_TOKEN = Long.MAX_VALUE - 2;
    public static final long SESSION_CAPABILITY_TOKEN = Long.MAX_VALUE - 3;
    public static final int HISTORY_ANSWER_MASK = 30 | (1 << StudyKeys.UNDO);
    public static final int HISTORY_PENDING_ANSWER_MASK = HISTORY_ANSWER_MASK | (1 << SAVE);
    public static final int HISTORY_RECEIPT_MASK = (1 << StudyKeys.UNDO) | (1 << SAVE);
    public static final int ACK = 0xff;
    public static final int HIDDEN = 0xfe;
    public static final class StudyTag {
        public final long token;
        public final int mask;
        private StudyTag(long token, int mask) { this.token = token; this.mask = mask; }
    }
    public static final StudyTag PLAIN = new StudyTag(0, 0);

    public static final class TextFrame {
        public final StudyTag tag;
        public final String text;
        public final boolean saved;
        public final boolean session;
        public final int event, lastEase, pendingCount;

        private TextFrame(StudyTag tag, String text, boolean saved) {
            this(tag, text, false, saved ? EVENT_SAVED : EVENT_NONE, 0, 0);
        }

        private TextFrame(StudyTag tag, String text, boolean session, int event, int lastEase, int pendingCount) {
            this.tag = tag;
            this.text = text;
            this.session = session;
            this.event = event;
            this.saved = event == EVENT_SAVED;
            this.lastEase = lastEase;
            this.pendingCount = pendingCount;
        }
    }

    /** The save flag and wide action mask require a negotiated v2 peer. */
    public static byte[] textFrame(String text, long token, int mask) {
        return encodeText(text, token, mask, false);
    }

    /** Carry a verified save receipt on the current side, including a partially saved review queue. */
    public static byte[] savedTextFrame(String text, long token, int mask) {
        return encodeText(text, token, mask, true);
    }

    private static byte[] encodeText(String text, long token, int mask, boolean saved) {
        if (token >= SESSION_CAPABILITY_TOKEN || !validTextTag(token, mask) || !validText(text)
                || (saved && !receiptSide(mask))) {
            throw new IllegalArgumentException("Invalid study text");
        }
        byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
        boolean wide = mask == SAVE_QUESTION_MASK || historyMask(mask) || saved;
        ByteBuffer out = ByteBuffer.allocate(TEXT_HEADER + (wide ? 2 : 0) + encoded.length);
        out.putInt(wide ? TEXT_MAGIC_V2 : TEXT_MAGIC).putLong(token);
        if (wide) out.putShort((short) mask).put((byte) (saved ? SAVED : 0));
        else out.put((byte) mask);
        return out.put(encoded).array();
    }

    public static byte[] sessionTextFrame(String text, long token, int mask, int event, int lastEase, int pendingCount) {
        if (!sessionTag(token, mask) || !sessionFields(event, lastEase, pendingCount) || !validText(text)) {
            throw new IllegalArgumentException("Invalid session side");
        }
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(SESSION_HEADER + body.length).putInt(TEXT_MAGIC_V3).putLong(token)
                .putShort((short) mask).put((byte) event).put((byte) lastEase).putInt(pendingCount).put(body).array();
    }

    private static boolean sessionFields(int event, int ease, int count) {
        return event >= EVENT_NONE && event <= EVENT_UNDO && ease >= 0 && ease <= 4 && count >= 0;
    }

    private static boolean sessionTag(long token, int mask) {
        if (token == 0) return mask == 0;
        if (token < 0 || token >= SESSION_CAPABILITY_TOKEN || (mask & ~2047) != 0) return false;
        int base = mask & 511;
        return mask == (1 << StudyKeys.PAUSE) || validTextTag(token, base);
    }

    private static boolean receiptSide(int mask) {
        return mask == 0 || mask == 1 || mask == 30 || mask == SAVE_QUESTION_MASK || historyMask(mask);
    }

    public static boolean historyMask(int mask) {
        return mask == HISTORY_ANSWER_MASK || mask == HISTORY_PENDING_ANSWER_MASK || mask == HISTORY_RECEIPT_MASK;
    }

    private static boolean validTextTag(long token, int mask) {
        return token == 0 && mask == 0 || token > 0 && (mask == 1 || mask == 30
                || mask == UNDO_QUESTION_MASK || mask == SAVE_QUESTION_MASK || historyMask(mask));
    }

    private static boolean validText(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_TEXT_CODE_POINTS * 2) return false;
        int count = 0;
        boolean hasContent = false;
        for (int i = 0; i < value.length();) {
            int cp = value.codePointAt(i);
            if (++count > MAX_TEXT_CODE_POINTS || cp >= 0xd800 && cp <= 0xdfff) return false;
            if (Character.isISOControl(cp) && cp != '\n' && cp != '\t' && cp != '\r') return false;
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)
                    && Character.getType(cp) != Character.FORMAT) hasContent = true;
            i += Character.charCount(cp);
        }
        return hasContent;
    }

    private static int packetMagic(byte[] packet) {
        return packet.length < 4 ? 0 : ByteBuffer.wrap(packet).getInt();
    }

    /** Returns null for an image. An identified but invalid text payload must never enable input. */
    public static TextFrame readTextFrame(byte[] packet) throws IOException {
        int magic = packetMagic(packet);
        boolean session = magic == TEXT_MAGIC_V3;
        boolean wide = magic == TEXT_MAGIC_V2;
        if (!session && !wide && magic != TEXT_MAGIC) return null;
        int header = session ? SESSION_HEADER : wide ? TEXT_HEADER + 2 : TEXT_HEADER;
        if (packet.length <= header || packet.length > header + 4 * MAX_TEXT_CODE_POINTS) {
            throw new IOException("Invalid study text size");
        }
        ByteBuffer in = ByteBuffer.wrap(packet);
        in.position(4);
        long token = in.getLong();
        int mask = wide || session ? in.getShort() & 0xffff : in.get() & 255;
        int flags = wide || session ? in.get() & 255 : 0;
        int ease = session ? in.get() & 255 : 0;
        int count = session ? in.getInt() : 0;
        if (session ? !sessionTag(token, mask) || !sessionFields(flags, ease, count)
                : !validTextTag(token, mask) || (!wide && historyMask(mask))
                || (flags & ~SAVED) != 0 || (flags == SAVED && !receiptSide(mask))) {
            throw new IOException("Invalid study side");
        }
        try {
            String value = StandardCharsets.UTF_8.newDecoder().decode(in).toString();
            if (!validText(value)) throw new IOException("Invalid study text");
            return new TextFrame(mask == 0 ? PLAIN : new StudyTag(token, mask), value, session, flags, ease, count);
        } catch (CharacterCodingException malformed) {
            throw new IOException("Malformed UTF-8 study text", malformed);
        }
    }

    public static final class StudyScroll {
        public final StudyTag tag;
        public final int direction;

        private StudyScroll(long token, int mask, int direction) {
            this.tag = new StudyTag(token, mask);
            this.direction = direction;
        }
    }

    public static byte[] studyScroll(long token, int mask, int direction) {
        if (token <= 0 || (!validTextTag(token, mask) && !sessionTag(token, mask)) || (direction != -1 && direction != 1)) {
            throw new IllegalArgumentException("Invalid study scroll");
        }
        boolean wide = mask > 255 || historyMask(mask);
        ByteBuffer out = ByteBuffer.allocate(TEXT_HEADER + (wide ? 2 : 1));
        out.putInt(wide ? SCROLL_MAGIC_V2 : SCROLL_MAGIC).putLong(token);
        if (wide) out.putShort((short) mask);
        else out.put((byte) mask);
        return out.put((byte) direction).array();
    }

    public static StudyScroll readStudyScroll(byte[] packet) throws IOException {
        int magic = packetMagic(packet);
        boolean wide = magic == SCROLL_MAGIC_V2;
        if (!wide && magic != SCROLL_MAGIC) return null;
        if (packet.length != TEXT_HEADER + (wide ? 2 : 1)) throw new IOException("Invalid scroll size");
        ByteBuffer in = ByteBuffer.wrap(packet);
        in.position(4);
        long token = in.getLong();
        int mask = wide ? in.getShort() & 0xffff : in.get() & 255;
        int direction = in.get();
        if (token <= 0 || (!validTextTag(token, mask) && !sessionTag(token, mask)) || (!wide && historyMask(mask)) || (direction != -1 && direction != 1)) {
            throw new IOException("Invalid study scroll");
        }
        return new StudyScroll(token, mask, direction);
    }

    public static byte[] studyFrame(byte[] jpeg, long token, int mask) {
        if (jpeg.length < 2 || jpeg[0] != (byte) 0xff || jpeg[1] != (byte) 0xd8
                || jpeg.length > MAX_FRAME_BYTES - MARKER_BYTES || token <= 0 || (mask & ~31) != 0) {
            throw new IllegalArgumentException("Invalid study frame");
        }
        ByteBuffer out = ByteBuffer.allocate(jpeg.length + MARKER_BYTES);
        out.putShort((short) 0xffd8).putShort((short) 0xffef).putShort((short) 16);
        out.putInt(FRAME_MAGIC).put((byte) 1).putLong(token).put((byte) mask);
        out.put(jpeg, 2, jpeg.length - 2);
        return out.array();
    }

    public static StudyTag studyTag(byte[] jpeg) {
        try {
            TextFrame text = readTextFrame(jpeg);
            if (text != null) return text.tag;
            StudyScroll scroll = readStudyScroll(jpeg);
            if (scroll != null) return scroll.tag;
        } catch (IOException malformed) {
            return PLAIN;
        }
        if (jpeg.length < MARKER_BYTES + 2 || jpeg[0] != (byte) 0xff || jpeg[1] != (byte) 0xd8
                || jpeg[2] != (byte) 0xff || jpeg[3] != (byte) 0xef) return PLAIN;
        ByteBuffer in = ByteBuffer.wrap(jpeg);
        if (in.getShort(4) != 16 || in.getInt(6) != FRAME_MAGIC || in.get(10) != 1) return PLAIN;
        long token = in.getLong(11);
        int mask = in.get(19) & 255;
        return token > 0 && mask <= 31 ? new StudyTag(token, mask) : PLAIN;
    }

    public static final class StudyInput {
        public final long token;
        public final int action;
        public final int requestId, kind, offset;
        private StudyInput(long token, int action) { this(token, action, 0, 0, 0); }
        private StudyInput(long token, int action, int requestId, int kind, int offset) {
            this.token = token; this.action = action;
            this.requestId = requestId; this.kind = kind; this.offset = offset;
        }
    }

    public static void writeStudyInput(OutputStream stream, long token, int action) throws IOException {
        checkStudyInput(token, action);
        DataOutputStream out = new DataOutputStream(stream);
        out.writeInt(INPUT_MAGIC);
        out.writeLong(token);
        out.writeByte(action);
        out.flush();
    }

    public static StudyInput readStudyInput(InputStream stream) throws IOException {
        DataInputStream in = new DataInputStream(stream);
        int magic = in.readInt();
        if (magic == REVIEW_REQUEST) {
            int id = in.readInt(), offset = in.readInt(), kind = in.readUnsignedByte();
            if (!pageAddress(id, kind, offset)) throw new IOException("Invalid review request");
            return new StudyInput(0, -1, id, kind, offset);
        }
        if (magic != INPUT_MAGIC) throw new IOException("Unrecognized study input");
        long token = in.readLong();
        int action = in.readUnsignedByte();
        checkStudyInput(token, action);
        return new StudyInput(token, action);
    }

    private static void checkStudyInput(long token, int action) throws IOException {
        if (token <= 0 || (action != ACK && action != HIDDEN && action != StudyKeys.UNDO && action != SAVE
                && action != StudyKeys.REDO && action != StudyKeys.PAUSE
                && (action < 0 || action > 4))) {
            throw new IOException("Invalid study input");
        }
    }

    private static boolean pageAddress(int id, int kind, int offset) {
        return id > 0 && (kind == LIST_PENDING || kind == LIST_DIFFICULT) && offset >= 0;
    }

    public static void writeReviewRequest(OutputStream stream, int requestId, int kind, int offset) throws IOException {
        if (!pageAddress(requestId, kind, offset)) throw new IOException("Invalid review request");
        DataOutputStream out = new DataOutputStream(stream);
        out.writeInt(REVIEW_REQUEST); out.writeInt(requestId); out.writeInt(offset); out.writeByte(kind); out.flush();
    }

    public static final class ReviewItem {
        public final long cardId;
        public final int ease;
        public final String question, answer;
        public ReviewItem(long cardId, int ease, String question, String answer) {
            if (cardId <= 0 || ease < 1 || ease > 4 || !validText(question) || !validText(answer)) {
                throw new IllegalArgumentException("Invalid review item");
            }
            this.cardId = cardId; this.ease = ease; this.question = question; this.answer = answer;
        }
    }

    public static final class ReviewPage {
        public final int requestId, kind, offset, total;
        public final List<ReviewItem> items;
        private ReviewPage(int id, int kind, int offset, int total, List<ReviewItem> items) {
            this.requestId = id; this.kind = kind; this.offset = offset; this.total = total;
            this.items = Collections.unmodifiableList(items);
        }
    }

    private static boolean validPage(int id, int kind, int offset, int total, int size) {
        return pageAddress(id, kind, offset) && total >= -1 && size >= 0 && size <= PAGE_SIZE
                && (total < 0 ? size == 0 : size == Math.min(PAGE_SIZE, Math.max(0, total - offset)));
    }

    public static byte[] reviewPageError(int id, int kind, int offset) {
        return reviewPageFrame(id, kind, offset, -1, Collections.emptyList());
    }

    public static byte[] reviewPageFrame(int id, int kind, int offset, int total, List<ReviewItem> items) {
        if (!validPage(id, kind, offset, total, items.size())) throw new IllegalArgumentException("Invalid page");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(REVIEW_PAGE); out.writeInt(id); out.writeByte(kind); out.writeInt(offset);
            out.writeInt(total); out.writeByte(items.size());
            for (ReviewItem item : items) {
                out.writeLong(item.cardId); out.writeByte(item.ease);
                out.writeUTF(item.question); out.writeUTF(item.answer);
            }
        } catch (IOException invalidItem) {
            throw new IllegalArgumentException("Invalid review page", invalidItem);
        }
        return bytes.toByteArray();
    }

    public static boolean isReviewPage(byte[] payload) { return packetMagic(payload) == REVIEW_PAGE; }

    public static ReviewPage readReviewPage(byte[] payload) throws IOException {
        if (!isReviewPage(payload)) return null;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            in.readInt();
            int id = in.readInt(), kind = in.readUnsignedByte(), offset = in.readInt(), total = in.readInt();
            int size = in.readUnsignedByte();
            if (!validPage(id, kind, offset, total, size)) throw new IOException("Invalid review page");
            List<ReviewItem> items = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                items.add(new ReviewItem(in.readLong(), in.readUnsignedByte(), in.readUTF(), in.readUTF()));
            }
            if (in.available() != 0) throw new IOException("Trailing review data");
            return new ReviewPage(id, kind, offset, total, items);
        } catch (IllegalArgumentException invalidItem) {
            throw new IOException("Invalid review item", invalidItem);
        }
    }

    private Wire() {}

    public static byte[] readFrame(InputStream stream) throws IOException {
        DataInputStream input = new DataInputStream(stream);
        int length = input.readInt();
        checkLength(length);
        byte[] frame = new byte[length];
        input.readFully(frame);
        return frame;
    }

    public static void writeFrame(OutputStream stream, byte[] frame) throws IOException {
        checkLength(frame.length);
        DataOutputStream output = new DataOutputStream(stream);
        output.writeInt(frame.length);
        output.write(frame);
        output.flush();
    }

    private static void checkLength(int length) throws IOException {
        if (length <= 0 || length > MAX_FRAME_BYTES) {
            throw new IOException("Invalid frame size: " + length);
        }
    }
}
