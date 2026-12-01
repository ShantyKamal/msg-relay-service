package com.msgrelay.protocol;

public record DeliverAckFrame(String messageId) implements Frame {
}
