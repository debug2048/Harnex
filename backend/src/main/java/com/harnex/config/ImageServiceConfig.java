package com.harnex.config;

import java.util.List;
import lombok.Data;
import com.fasterxml.jackson.annotation.JsonAnySetter;

/** Image services have their own deployment configuration and never enter the text-model picker. */
@Data
public class ImageServiceConfig {
    private boolean enabled = true;
    private String label;
    private String profile = "openai-images";
    private String baseUrl;
    private String apiKey;
    /** Accepted for older configuration files; image requests now use the global network policy. */
    private String proxy;
    private String model;
    private String mainModel;
    private Defaults defaults = new Defaults(1, "auto", "auto", "png", "auto");
    private Capabilities capabilities = new Capabilities();
    private long timeoutMillis = 300_000;
    private Pricing pricing;
    /** Configuration values are converted to execution parameters by the image adapter. */
    public record Defaults(Integer count, String size, String quality, String format, String background) {
        public Defaults {
            if (count != null && (count < 1 || count > 16)) throw new IllegalArgumentException("image count must be 1..16");
            for (String value : new String[] { size, quality, format, background }) {
                if (value != null && (value.isBlank() || value.length() > 64)) throw new IllegalArgumentException("invalid image parameter");
            }
        }
        @JsonAnySetter public void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("unknown field: " + name);
        }
    }
    @Data public static class Capabilities {
        private boolean generate = true;
        private boolean edit = true;
        private boolean mask = true;
        private int maxCount = 10;
        private int maxSources = 16;
        private long maxSourceBytes = 32L * 1024 * 1024;
        /** Empty means protocol-valid dimensions; an explicit list remains an operator restriction. */
        private List<String> sizes = List.of();
        private List<String> qualities = List.of("auto", "low", "medium", "high", "xhigh", "max");
        private List<String> formats = List.of("png", "jpeg", "webp");
        private List<String> backgrounds = List.of("auto", "opaque", "transparent");
    }
    public record Pricing(String version, String currency, Double perImage, Double textInputPerMillion,
        Double imageInputPerMillion, Double imageOutputPerMillion) {}
}
