package com.pb.pilot.model;

import java.util.List;

public record ChatRequest(String sessionId, String customerId, String message) {
}
