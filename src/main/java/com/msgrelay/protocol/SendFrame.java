package com.msgrelay.protocol;

public record SendFrame(String messageId, String recipientId, String payload) implements Frame {
}
