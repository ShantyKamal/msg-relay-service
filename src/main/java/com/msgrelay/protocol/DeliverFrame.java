package com.msgrelay.protocol;

public record DeliverFrame(String messageId, String senderId, String payload) implements Frame {
}
