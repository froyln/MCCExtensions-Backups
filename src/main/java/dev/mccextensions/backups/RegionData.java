package dev.mccextensions.backups;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

final class RegionData {
    private static final int SECTOR = 4096;

    private RegionData() {}

    static void validate(InputStream source, long size) throws IOException {
        if (size < 2 * SECTOR || size % SECTOR != 0) throw new IOException("Invalid region size");
        DataInputStream in = new DataInputStream(source);
        long[] locations = new long[1024];
        for (int i = 0; i < locations.length; i++) locations[i] = in.readInt() & 0xffffffffL;
        Arrays.sort(locations);
        long position = SECTOR;
        long nextSector = 2;
        for (long location : locations) {
            if (location == 0) continue;
            long offset = location >>> 8;
            int sectors = (int) (location & 255);
            if (offset < nextSector || sectors == 0 || offset + sectors > size / SECTOR) {
                throw new IOException("Invalid region sector allocation");
            }
            nextSector = offset + sectors;
            long start = offset * SECTOR;
            while (position < start) {
                long skipped = in.skip(start - position);
                if (skipped <= 0) throw new IOException("Truncated region");
                position += skipped;
            }
            int length = in.readInt();
            if (length < 2 || length > sectors * SECTOR - 4) throw new IOException("Invalid region chunk length");
            int codec = in.readUnsignedByte();
            if (codec != 1 && codec != 2) throw new IOException("Unsupported region chunk compression");
            byte[] chunk = new byte[length - 1];
            in.readFully(chunk);
            position += 4 + length;
            InputStream compressed = new ByteArrayInputStream(chunk);
            LevelData.validateCompound(codec == 1 ? new GZIPInputStream(compressed)
                    : new InflaterInputStream(compressed), "Level");
        }
    }
}
