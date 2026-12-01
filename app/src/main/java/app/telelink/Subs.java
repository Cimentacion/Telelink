package app.telelink;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Prepara un archivo de subtítulos (.srt o .vtt) para la tele: siempre SRT en UTF-8. */
final class Subs {

    private Subs() {
    }

    private static final Pattern VTT_TIME = Pattern.compile(
            "^\\s*((?:\\d{1,2}:)?\\d{2}:\\d{2})[.,](\\d{3})\\s*-->\\s*((?:\\d{1,2}:)?\\d{2}:\\d{2})[.,](\\d{3}).*$");

    static byte[] toSrt(byte[] raw, String name) throws IOException {
        String text = decode(raw);
        if (text.startsWith("﻿")) text = text.substring(1);
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        if (!text.contains("-->")) {
            throw new IOException("Ese archivo no parece de subtítulos. Tiene que ser .srt o .vtt.");
        }
        boolean vtt = text.trim().startsWith("WEBVTT")
                || (name != null && name.toLowerCase(java.util.Locale.US).endsWith(".vtt"));
        String srt = vtt ? fromVtt(text) : text.trim() + "\n";
        return srt.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8);
    }

    /** UTF-8 si es válido; si no, se toma como Windows-1252, que es como vienen muchos .srt en español. */
    private static String decode(byte[] raw) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            Charset cp;
            try {
                cp = Charset.forName("windows-1252");
            } catch (Exception x) {
                cp = StandardCharsets.ISO_8859_1;
            }
            return new String(raw, cp);
        }
    }

    private static String fromVtt(String text) {
        StringBuilder out = new StringBuilder();
        int n = 0;
        boolean inCue = false;
        for (String line : text.split("\n")) {
            Matcher m = VTT_TIME.matcher(line);
            if (m.matches()) {
                if (inCue) out.append('\n');
                out.append(++n).append('\n')
                        .append(hours(m.group(1))).append(',').append(m.group(2))
                        .append(" --> ")
                        .append(hours(m.group(3))).append(',').append(m.group(4)).append('\n');
                inCue = true;
            } else if (inCue) {
                if (line.trim().isEmpty()) {
                    out.append('\n');
                    inCue = false;
                } else {
                    // Quita las etiquetas de voz y estilo propias de VTT; deja cursiva y negrita.
                    out.append(line.replaceAll("</?(?:c|v|lang|ruby|rt)(?:[ .][^>]*)?>", "")
                            .replaceAll("<\\d{2}:\\d{2}:\\d{2}\\.\\d{3}>", "")).append('\n');
                }
            }
            // Fuera de un subtítulo: cabecera WEBVTT, notas, estilos e identificadores. Se descartan.
        }
        if (inCue) out.append('\n');
        return out.toString();
    }

    private static String hours(String t) {
        String[] p = t.split(":");
        if (p.length == 2) return "00:" + t;
        return (p[0].length() == 1 ? "0" : "") + t;
    }
}
