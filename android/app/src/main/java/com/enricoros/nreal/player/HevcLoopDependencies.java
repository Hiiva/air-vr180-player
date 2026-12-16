package com.enricoros.nreal.player;

import androidx.media3.common.Format;
import androidx.media3.container.ParsableNalUnitBitArray;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Conservative reference-picture tracing for the hidden part of a closed loop GOP. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class HevcLoopDependencies {
  private static final class Rps {
    final int[] delta;
    final boolean[] used;
    Rps(int[] delta, boolean[] used) { this.delta = delta; this.used = used; }
  }
  private static final class Sps {
    int pocBits;
    boolean separatePlane, longTerm;
    final ArrayList<Rps> sets = new ArrayList<>();
  }
  private static final class Pps {
    Sps sps;
    boolean outputFlag;
    int extraBits;
  }
  private static final class Picture {
    final int poc, layer, type, lsb, pocBits;
    final Rps rps;
    Picture(int poc, int layer, int type, int lsb, int pocBits, Rps rps) {
      this.poc = poc; this.layer = layer; this.type = type; this.rps = rps;
      this.lsb = lsb; this.pocBits = pocBits;
    }
  }
  private final Map<Integer, Sps> sps = new HashMap<>();
  private final Map<Integer, Pps> pps = new HashMap<>();
  private int prevPoc, prevLsb;
  private boolean havePrevious;

  static boolean[] retain(Format format, ByteBuffer bytes, int[] offsets, int[] sizes,
      boolean[] hidden) {
    try {
      HevcLoopDependencies parser = new HevcLoopDependencies();
      for (byte[] initialization : format.initializationData)
        parser.parameters(ByteBuffer.wrap(initialization), 0, initialization.length);
      if (parser.sps.isEmpty() || parser.pps.isEmpty()) throw new IllegalArgumentException("missing parameter sets");
      boolean[] keep = new boolean[hidden.length];
      int[][] dependencies = new int[hidden.length][];
      Picture[] pictures = new Picture[hidden.length];
      Map<Integer, Integer> byPoc = new HashMap<>();
      for (int i = 0; i < hidden.length; i++) {
        Picture picture = parser.picture(bytes, offsets[i], sizes[i]);
        if (picture == null) throw new IllegalArgumentException("unsupported picture at " + i);
        pictures[i] = picture;
        if (picture.type >= 16 && picture.type <= 20) byPoc.clear();
        ArrayList<Integer> refs = new ArrayList<>();
        if (picture.rps != null) {
          for (int j = 0; j < picture.rps.delta.length; j++) {
            if (!picture.rps.used[j]) continue;
            Integer dependency = byPoc.get(picture.poc + picture.rps.delta[j]);
            // A leading open-GOP picture may refer to a previous GOP. Do not try to
            // optimize a stream whose reference graph cannot be proved complete.
            refs.add(dependency == null ? -1 : dependency);
          }
        }
        dependencies[i] = new int[refs.size()];
        for (int j = 0; j < refs.size(); j++) dependencies[i][j] = refs.get(j);
        byPoc.put(picture.poc, i);
        // Keep the random access pictures and every displayed picture. Hidden
        // leading RASL pictures may depend on data before the cached GOP.
        keep[i] = !hidden[i] || (picture.type >= 16 && picture.type <= 23);
      }
      for (int i = keep.length - 1; i >= 0; i--)
        if (keep[i]) for (int dependency : dependencies[i]) {
          if (dependency < 0) throw new IllegalArgumentException("incomplete reference graph at " + i);
          keep[dependency] = true;
        }
      // Skipping a temporal-id-zero picture must not change the inferred POC MSB
      // of any retained picture. If the sequence crosses a POC wrap ambiguously,
      // leave all dependency pictures intact.
      int prevPoc = 0, prevLsb = 0;
      boolean havePrevious = false;
      for (int i = 0; i < keep.length; i++) {
        if (!keep[i]) continue;
        Picture p = pictures[i];
        int max = 1 << p.pocBits;
        int msb = havePrevious ? prevPoc - prevLsb : 0;
        if (havePrevious && p.lsb < prevLsb && prevLsb - p.lsb >= max / 2) msb += max;
        else if (havePrevious && p.lsb > prevLsb && p.lsb - prevLsb > max / 2) msb -= max;
        if (p.type >= 16 && p.type <= 20) msb = 0;
        int poc = msb + p.lsb;
        if (poc != p.poc) return null;
        if (p.layer == 0 && p.type != 6 && p.type != 7 && p.type != 8 && p.type != 9) {
          prevPoc = poc; prevLsb = p.lsb; havePrevious = true;
        }
      }
      return keep;
    } catch (RuntimeException error) {
      com.enricoros.nreal.AppLog.w("ProgressiveLoop", "Dependency tracing unavailable", error);
      return null;
    }
  }

  private void parameters(ByteBuffer bytes, int offset, int size) {
    int end = offset + size;
    int start = startCode(bytes, offset, end);
    while (start >= 0) {
      int header = start + 3;
      int next = startCode(bytes, header + 2, end);
      int limit = next < 0 ? end : next;
      if (header + 2 < limit) {
        int type = (bytes.get(header) & 0x7e) >> 1;
        if (type == 33) parseSps(bits(bytes, header, limit));
        if (type == 34) parsePps(bits(bytes, header, limit));
      }
      start = next;
    }
  }

  private Picture picture(ByteBuffer bytes, int offset, int size) {
    int end = offset + size;
    int start = startCode(bytes, offset, end);
    while (start >= 0) {
      int header = start + 3;
      if (header + 2 >= end) return null;
      int type = (bytes.get(header) & 0x7e) >> 1;
      if (type == 33 || type == 34) {
        int next = startCode(bytes, header + 2, end);
        ParsableNalUnitBitArray b = bits(bytes, header, next < 0 ? end : next);
        if (type == 33) parseSps(b); else parsePps(b);
        start = next;
        continue;
      }
      if (type <= 31) {
        int layerId = ((bytes.get(header) & 1) << 5) | ((bytes.get(header + 1) & 0xf8) >> 3);
        int temporalId = (bytes.get(header + 1) & 7) - 1;
        if (layerId != 0 || temporalId < 0) return null;
        ParsableNalUnitBitArray b = bits(bytes, header, Math.min(end, header + 8192));
        if (!b.readBit()) return null;
        if (type >= 16 && type <= 23) b.skipBit();
        Pps p = pps.get(ue(b));
        if (p == null || p.sps.longTerm) return null;
        b.skipBits(p.extraBits);
        int sliceType = ue(b);
        if (sliceType > 2) return null;
        if (p.outputFlag) b.skipBit();
        if (p.sps.separatePlane) b.skipBits(2);
        int poc = 0, lsb = 0;
        Rps refs = null;
        if (type != 19 && type != 20) {
          lsb = b.readBits(p.sps.pocBits);
          int max = 1 << p.sps.pocBits;
          int msb = havePrevious ? prevPoc - prevLsb : 0;
          if (havePrevious && lsb < prevLsb && prevLsb - lsb >= max / 2) msb += max;
          else if (havePrevious && lsb > prevLsb && lsb - prevLsb > max / 2) msb -= max;
          if (type >= 16 && type <= 18) msb = 0;
          poc = msb + lsb;
          if (!b.readBit()) refs = parseRps(b, p.sps.sets, true);
          else {
            int count = p.sps.sets.size();
            if (count == 0) return null;
            int index = count == 1 ? 0 : b.readBits(32 - Integer.numberOfLeadingZeros(count - 1));
            refs = p.sps.sets.get(index);
          }
        }
        if (temporalId == 0 && type != 6 && type != 7 && type != 8 && type != 9) {
          havePrevious = true;
          prevPoc = poc;
          prevLsb = lsb;
        }
        return new Picture(poc, temporalId, type, lsb, p.sps.pocBits, refs);
      }
      start = startCode(bytes, header + 2, end);
    }
    return null;
  }

  private void parseSps(ParsableNalUnitBitArray b) {
    b.skipBits(4);
    int subLayers = b.readBits(3);
    b.skipBit();
    b.skipBits(96);
    boolean[] profile = new boolean[subLayers], level = new boolean[subLayers];
    for (int i = 0; i < subLayers; i++) { profile[i] = b.readBit(); level[i] = b.readBit(); }
    if (subLayers > 0) b.skipBits(2 * (8 - subLayers));
    for (int i = 0; i < subLayers; i++) {
      if (profile[i]) b.skipBits(88);
      if (level[i]) b.skipBits(8);
    }
    int id = ue(b);
    int chroma = ue(b);
    Sps s = new Sps();
    s.separatePlane = chroma == 3 && b.readBit();
    ue(b); ue(b);
    if (b.readBit()) for (int i = 0; i < 4; i++) ue(b);
    ue(b); ue(b);
    s.pocBits = ue(b) + 4;
    if (s.pocBits > 16) throw new IllegalArgumentException();
    for (int i = b.readBit() ? 0 : subLayers; i <= subLayers; i++) {
      ue(b); ue(b); ue(b);
    }
    for (int i = 0; i < 6; i++) ue(b);
    if (b.readBit() && b.readBit()) {
      for (int size = 0; size < 4; size++) {
        for (int matrix = 0; matrix < 6; matrix += size == 3 ? 3 : 1) {
          if (!b.readBit()) ue(b);
          else {
            if (size > 1) b.readSignedExpGolombCodedInt();
            int count = Math.min(64, 1 << (4 + 2 * size));
            for (int i = 0; i < count; i++) b.readSignedExpGolombCodedInt();
          }
        }
      }
    }
    b.skipBits(2);
    if (b.readBit()) { b.skipBits(8); ue(b); ue(b); b.skipBit(); }
    int count = ue(b);
    if (count > 64) throw new IllegalArgumentException();
    for (int i = 0; i < count; i++) s.sets.add(parseRps(b, s.sets, false));
    s.longTerm = b.readBit();
    sps.put(id, s);
  }

  private void parsePps(ParsableNalUnitBitArray b) {
    int id = ue(b);
    Pps p = new Pps();
    p.sps = sps.get(ue(b));
    if (p.sps == null) throw new IllegalArgumentException();
    b.skipBit();
    p.outputFlag = b.readBit();
    p.extraBits = b.readBits(3);
    pps.put(id, p);
  }

  private static Rps parseRps(ParsableNalUnitBitArray b, List<Rps> sets, boolean inSlice) {
    int index = sets.size();
    if (index > 0 && b.readBit()) {
      int deltaIndex = inSlice ? ue(b) + 1 : 1;
      Rps ref = sets.get(index - deltaIndex);
      int sign = b.readBit() ? -1 : 1;
      int delta = sign * (ue(b) + 1);
      ArrayList<int[]> result = new ArrayList<>();
      for (int j = 0; j <= ref.delta.length; j++) {
        boolean used = b.readBit();
        boolean retain = used || b.readBit();
        int d = (j == ref.delta.length ? 0 : ref.delta[j]) + delta;
        if (retain && d != 0) result.add(new int[]{d, used ? 1 : 0});
      }
      result.sort((a, c) -> {
        if ((a[0] < 0) != (c[0] < 0)) return a[0] < 0 ? -1 : 1;
        return a[0] < 0 ? Integer.compare(c[0], a[0]) : Integer.compare(a[0], c[0]);
      });
      int[] offsets = new int[result.size()];
      boolean[] used = new boolean[result.size()];
      for (int j = 0; j < offsets.length; j++) {
        offsets[j] = result.get(j)[0]; used[j] = result.get(j)[1] != 0;
      }
      return new Rps(offsets, used);
    }
    int negative = ue(b), positive = ue(b);
    if (negative + positive > 64) throw new IllegalArgumentException();
    int[] offsets = new int[negative + positive];
    boolean[] used = new boolean[offsets.length];
    int delta = 0;
    for (int j = 0; j < negative; j++) {
      delta -= ue(b) + 1; offsets[j] = delta; used[j] = b.readBit();
    }
    delta = 0;
    for (int j = negative; j < offsets.length; j++) {
      delta += ue(b) + 1; offsets[j] = delta; used[j] = b.readBit();
    }
    return new Rps(offsets, used);
  }

  private static int startCode(ByteBuffer bytes, int start, int end) {
    for (int i = start; i + 2 < end; i++)
      if (bytes.get(i) == 0 && bytes.get(i + 1) == 0 && bytes.get(i + 2) == 1) return i;
    return -1;
  }
  private static ParsableNalUnitBitArray bits(ByteBuffer bytes, int start, int end) {
    byte[] data = new byte[end - start];
    ByteBuffer input = bytes.duplicate();
    input.position(start).limit(end);
    input.get(data);
    return new ParsableNalUnitBitArray(data, 2, data.length);
  }
  private static int ue(ParsableNalUnitBitArray b) {
    int n = b.readUnsignedExpGolombCodedInt();
    if (n < 0 || n > 100000000) throw new IllegalArgumentException();
    return n;
  }
}
