package com.msgrelay.protocol;

public record ErrorFrame(String code, String message) implements Frame {
}
