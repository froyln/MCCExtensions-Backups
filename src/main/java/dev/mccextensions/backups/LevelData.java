package dev.mccextensions.backups;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;

final class LevelData {
    private static final int MAX_BYTES = 64 * 1024 * 1024;

    private LevelData() {}

    static void validate(InputStream source) throws IOException {
        try (InputStream raw = source;
             GZIPInputStream gzip = new GZIPInputStream(raw) {
                 private int remaining = MAX_BYTES;

                 @Override
                 public int read(byte[] bytes, int offset, int length) throws IOException {
                     int count = super.read(bytes, offset, length);
                     if (count > 0 && (remaining -= count) < 0) throw new IOException("NBT exceeds 64 MiB");
                     return count;
                 }
             };
             DataInputStream in = new DataInputStream(new BufferedInputStream(gzip))) {
            if (in.readUnsignedByte() != 10) throw new IOException("Expected root compound");
            in.readUTF();
            boolean data = false;
            int type;
            while ((type = in.readUnsignedByte()) != 0) {
                if ("Data".equals(in.readUTF())) {
                    if (data || type != 10) throw new IOException("Invalid Data compound");
                    if (!readCompound(in, 1)) throw new IOException("Empty Data compound");
                    data = true;
                } else {
                    readPayload(in, type, 1);
                }
            }
            if (!data || in.read() != -1) throw new IOException("Missing Data or trailing NBT");
        } catch (IOException failure) {
            throw new IOException("Invalid level.dat: " + failure.getMessage(), failure);
        }
    }

    private static boolean readCompound(DataInputStream in, int depth) throws IOException {
        int child = in.readUnsignedByte();
        if (child == 0) return false;
        do {
            in.readUTF();
            readPayload(in, child, depth + 1);
            child = in.readUnsignedByte();
        } while (child != 0);
        return true;
    }

    private static void readPayload(DataInputStream in, int type, int depth) throws IOException {
        if (depth > 512) throw new IOException("NBT nesting exceeds 512");
        switch (type) {
            case 1: in.readByte(); break;
            case 2: in.readShort(); break;
            case 3: case 5: in.readInt(); break;
            case 4: case 6: in.readLong(); break;
            case 7: case 11: case 12:
                int width = type == 7 ? 1 : type == 11 ? 4 : 8;
                int count = in.readInt();
                if (count < 0 || count > MAX_BYTES / width || in.skipBytes(count * width) != count * width) {
                    throw new IOException("Invalid NBT array");
                }
                break;
            case 8: in.readUTF(); break;
            case 9:
                int element = in.readUnsignedByte();
                int size = in.readInt();
                if (size < 0 || element > 12 || (element == 0 && size != 0)) {
                    throw new IOException("Invalid NBT list");
                }
                for (int i = 0; i < size; i++) readPayload(in, element, depth + 1);
                break;
            case 10:
                readCompound(in, depth);
                break;
            default: throw new IOException("Unknown NBT type " + type);
        }
    }
}
