package net.teamfruit.eewbot.entity.dmdata.ws;

import com.google.gson.annotations.SerializedName;
import org.jetbrains.annotations.Nullable;

public class DmdataWSMessage {

    private final Type type;

    public DmdataWSMessage(Type type) {
        this.type = type;
    }

    public Type getType() {
        return this.type;
    }

    @Override
    public String toString() {
        return "DmdataWSMessage{" +
                "type=" + this.type +
                '}';
    }

    public enum Type {
        @SerializedName("start")
        START,
        @SerializedName("ping")
        PING,
        @SerializedName("pong")
        PONG,
        @SerializedName("data")
        DATA,
        @SerializedName("error")
        ERROR;

        /** Maps the wire value of {@code type} without going through Gson; null if unknown. */
        public static @Nullable Type fromWire(@Nullable String value) {
            if (value == null)
                return null;
            return switch (value) {
                case "start" -> START;
                case "ping" -> PING;
                case "pong" -> PONG;
                case "data" -> DATA;
                case "error" -> ERROR;
                default -> null;
            };
        }
    }
}
