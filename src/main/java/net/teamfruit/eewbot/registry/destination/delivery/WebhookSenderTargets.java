package net.teamfruit.eewbot.registry.destination.delivery;

import java.io.ByteArrayOutputStream;
import java.util.Map;

/**
 * webhook-sender の {@code targets} 配列の中身（JSON 文字列をカンマ区切りしたもの、角括弧なし）を
 * 言語ごとに UTF-8 で事前シリアライズ済みにしたもの。
 * <p>
 * {@link DeliverySnapshot} 構築時に作られたバイト列のスライスを参照するだけなので、
 * 配信時には URL のエスケープも文字列の再構築も発生しない。
 */
public final class WebhookSenderTargets {

    record Slice(byte[] json, int end) {
    }

    private final Map<String, Slice[]> slicesByLang;

    WebhookSenderTargets(Map<String, Slice[]> slicesByLang) {
        this.slicesByLang = slicesByLang;
    }

    /**
     * Whether no target exists for the given language.
     */
    public boolean isEmpty(String lang) {
        return this.slicesByLang.get(lang) == null;
    }

    /**
     * Write the comma separated JSON strings of the given language's targets, without brackets.
     */
    public void writeTo(String lang, ByteArrayOutputStream out) {
        Slice[] slices = this.slicesByLang.get(lang);
        if (slices == null) {
            return;
        }
        boolean first = true;
        for (Slice slice : slices) {
            if (!first) {
                out.write(',');
            }
            out.write(slice.json(), 0, slice.end());
            first = false;
        }
    }
}
