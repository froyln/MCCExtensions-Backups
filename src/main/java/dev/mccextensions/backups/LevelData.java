package dev.mccextensions.backups;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;

final class LevelData {
    private static final int MAX_BYTES = 64 * 1024 * 1024;

    private LevelData() {}

    static void validate(InputStream source) throws IOException {
        try (InputStream raw = source) {
            validateCompound(new GZIPInputStream(raw), "Data");
        } catch (IOException failure) {
            throw new IOException("Invalid level.dat: " + failure.getMessage(), failure);
        }
    }

    static void validateCompound(InputStream decoded, String required) throws IOException {
        try (InputStream bounded = new FilterInputStream(decoded) {
                 private int remaining = MAX_BYTES;

                 @Override
                 public int read(byte[] bytes, int offset, int length) throws IOException {
                     int count = super.read(bytes, offset, length);
                     if (count > 0 && (remaining -= count) < 0) throw new IOException("NBT exceeds 64 MiB");
                     return count;
                 }
             };
             DataInputStream in = new DataInputStream(new BufferedInputStream(bounded))) {
            if (in.readUnsignedByte() != 10) throw new IOException("Expected root compound");
            in.readUTF();
            boolean data = false;
            int type;
            while ((type = in.readUnsignedByte()) != 0) {
                if (required.equals(in.readUTF())) {
                    if (data || type != 10) throw new IOException("Invalid " + required + " compound");
                    if (!readCompound(in, 1)) throw new IOException("Empty " + required + " compound");
                    data = true;
                } else {
                    readPayload(in, type, 1);
                }
            }
            if (!data || in.read() != -1) throw new IOException("Missing " + required + " or trailing NBT");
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
                if (count < 0 || count > MAX_BYTES / width) throw new IOException("Invalid NBT array");
                int bytes = count * width;
                byte[] buffer = new byte[Math.min(bytes, 8192)];
                while (bytes > 0) {
                    int n = Math.min(bytes, buffer.length);
                    in.readFully(buffer, 0, n);
                    bytes -= n;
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
