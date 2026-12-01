package com.msgrelay.protocol;

public record SendRejectedFrame(String messageId, String reason) implements Frame {
}
