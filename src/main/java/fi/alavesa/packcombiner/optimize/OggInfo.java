package fi.alavesa.packcombiner.optimize;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** The Vorbis identification header of an .ogg file: channels, sample rate and nominal bitrate, for the audio audit. */
public record OggInfo(int channels, int sampleRate, int nominalBitrate) {
    /** Null when the bytes are not a Vorbis-in-Ogg stream. */
    public static OggInfo parse(byte[] ogg) {
        try {
            if (ogg.length < 64 || ogg[0] != 'O' || ogg[1] != 'g' || ogg[2] != 'g' || ogg[3] != 'S') return null;
            int segs = ogg[26] & 0xff, data = 27 + segs;
            // packet type 1 + "vorbis"
            if (data + 30 > ogg.length || ogg[data] != 1 || ogg[data + 1] != 'v' || ogg[data + 2] != 'o') return null;
            ByteBuffer b = ByteBuffer.wrap(ogg).order(ByteOrder.LITTLE_ENDIAN);
            int channels = ogg[data + 11] & 0xff, rate = b.getInt(data + 12), nominal = b.getInt(data + 20);
            return new OggInfo(channels, rate, nominal);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
