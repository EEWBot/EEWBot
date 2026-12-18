package net.teamfruit.eewbot.registry.destination.delivery;

/**
 * webhook-sender への1リクエスト分の配信先。
 *
 * @param lang      言語コード
 * @param json      JSON 文字列化済み webhook URL のバッファ（他のバッチと共有される）
 * @param offset    このバッチの {@code targets} 要素（カンマ区切り、角括弧なし）の開始位置
 * @param length    同バイト長
 * @param targetIds 含まれる配信先ID（フォールバック用）
 */
public record WebhookSenderBatch(String lang, byte[] json, int offset, int length, long[] targetIds) {
}
