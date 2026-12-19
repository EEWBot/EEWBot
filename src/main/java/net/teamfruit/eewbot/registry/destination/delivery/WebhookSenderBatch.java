package net.teamfruit.eewbot.registry.destination.delivery;

import java.util.Objects;

/**
 * webhook-sender への1リクエスト分の配信先。
 * <p>
 * バッファと ID 配列はスナップショット（または {@link WebhookSenderTargets}）と共有しており、
 * バッチを作っても何もコピーしない。共有配列は書き換えないこと。
 *
 * @param lang    言語コード
 * @param json    JSON 文字列化済み webhook URL のバッファ（共有）
 * @param offset  このバッチの {@code targets} 要素（カンマ区切り、角括弧なし）の開始位置
 * @param length  同バイト長
 * @param ids     配信先IDの配列（共有）。このバッチの分は {@code [idsFrom, idsTo)}
 * @param idsFrom このバッチの最初の配信先の {@code ids} 上の位置
 * @param idsTo   このバッチの最後の配信先の次の位置
 */
public record WebhookSenderBatch(String lang, byte[] json, int offset, int length, long[] ids, int idsFrom, int idsTo) {

    public WebhookSenderBatch {
        Objects.checkFromToIndex(offset, offset + length, json.length);
        Objects.checkFromToIndex(idsFrom, idsTo, ids.length);
    }

    /**
     * Number of targets in this batch.
     */
    public int targetCount() {
        return this.idsTo - this.idsFrom;
    }

    /**
     * Target ID of the {@code index}-th target of this batch, in the order of its {@code targets} array.
     */
    public long targetId(int index) {
        Objects.checkIndex(index, targetCount());
        return this.ids[this.idsFrom + index];
    }
}
