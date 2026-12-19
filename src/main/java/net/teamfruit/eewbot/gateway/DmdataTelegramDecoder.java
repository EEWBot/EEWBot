package net.teamfruit.eewbot.gateway;

import net.teamfruit.eewbot.Codecs;
import net.teamfruit.eewbot.entity.dmdata.ws.DmdataWSData;
import net.teamfruit.eewbot.entity.jma.telegram.AbstractEEW;
import net.teamfruit.eewbot.entity.jma.telegram.VXSE43Impl;
import net.teamfruit.eewbot.entity.jma.telegram.VXSE45Impl;
import org.apache.commons.lang3.Strings;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipInputStream;

/** Turns a DMDATA WebSocket data message into an EEW telegram. Stateless. */
final class DmdataTelegramDecoder {

    private DmdataTelegramDecoder() {
    }

    private static final int INFLATE_BUFFER_SIZE = 8192;

    /** Returns the telegram XML bytes, undoing the transport compression if any. */
    static byte[] decodeBody(DmdataWSData data) throws IOException {
        if (Strings.CS.equals(data.getCompression(), "gzip"))
            return decompressGZIPBase64(data.getBody());
        if (Strings.CS.equals(data.getCompression(), "zip"))
            return decompressZipBase64(data.getBody());
        return data.getBody().getBytes(StandardCharsets.UTF_8);
    }

    /** Returns null for telegram types this bot does not handle. The raw XML is kept on the result. */
    static @Nullable AbstractEEW parse(String telegramType, byte[] xml) throws IOException {
        Class<? extends AbstractEEW> eewClass;
        if ("VXSE45".equals(telegramType)) {
            eewClass = VXSE45Impl.class;
        } else if ("VXSE43".equals(telegramType)) {
            eewClass = VXSE43Impl.class;
        } else {
            return null;
        }
        // Parse the bytes directly; the String is still needed for the raw payload downstream.
        AbstractEEW eew = Codecs.XML_MAPPER.readValue(xml, eewClass);
        eew.setRawData(new String(xml, StandardCharsets.UTF_8));
        return eew;
    }

    static byte[] decompressGZIPBase64(String compressedBase64) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(compressedBase64)), INFLATE_BUFFER_SIZE)) {
            return in.readAllBytes();
        }
    }

    static byte[] decompressZipBase64(String compressedBase64) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(compressedBase64)))) {
            in.getNextEntry();
            return in.readAllBytes();
        }
    }
}
