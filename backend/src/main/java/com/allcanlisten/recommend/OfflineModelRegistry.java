package com.allcanlisten.recommend;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.allcanlisten.recommend.RecommendModels.OfflineModelArtifact;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads and hot-caches versioned offline recommendation artifacts (popularity priors,
 * ItemCF neighbors, and low-dimensional content/behavior vectors) generated locally.
 * Smoothly falls back to rule-baseline when no artifact file is present.
 */
@Service
public class OfflineModelRegistry {
    private final JsonMapper json;
    private final String configuredPath;
    private volatile OfflineModelArtifact current = OfflineModelArtifact.BASELINE;

    public OfflineModelRegistry(
            JsonMapper json,
            @Value("${app.recommend.model-path:}") String configuredPath) {
        this.json = json;
        this.configuredPath = configuredPath == null ? "" : configuredPath.strip();
    }

    @PostConstruct
    void init() {
        List<Path> candidates = new ArrayList<>();
        if (!configuredPath.isEmpty()) {
            candidates.add(Path.of(configuredPath));
        } else {
            candidates.add(Path.of("recommendation", "artifacts", "model-v1.json"));
            candidates.add(Path.of("..", "recommendation", "artifacts", "model-v1.json"));
        }
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) {
                loadFromFile(p);
                return;
            }
        }
    }

    public OfflineModelArtifact current() {
        return current;
    }

    public boolean loadFromFile(Path path) {
        try {
            if (path == null || !Files.isRegularFile(path)) return false;
            JsonNode root = json.readTree(Files.readString(path));
            String version = root.path("artifactVersion").asString("offline-model-unknown");
            String datasetType = root.path("datasetType").asString("unknown");

            Map<String, Double> popularity = new LinkedHashMap<>();
            JsonNode popNode = root.path("popularity");
            if (popNode.isObject()) {
                for (var entry : popNode.properties()) {
                    popularity.put(entry.getKey(), clamp01(entry.getValue().asDouble(0.45)));
                }
            }

            Map<String, Map<String, Double>> itemCf = new LinkedHashMap<>();
            JsonNode cfNode = root.path("itemCfNeighbors");
            if (cfNode.isObject()) {
                for (var entry : cfNode.properties()) {
                    Map<String, Double> neighbors = new LinkedHashMap<>();
                    if (entry.getValue().isObject()) {
                        for (var n : entry.getValue().properties()) {
                            neighbors.put(n.getKey(), n.getValue().asDouble(0.0));
                        }
                    }
                    itemCf.put(entry.getKey(), Map.copyOf(neighbors));
                }
            }

            Map<String, List<Double>> vectors = new LinkedHashMap<>();
            JsonNode vecNode = root.path("itemVectors");
            if (vecNode.isObject()) {
                for (var entry : vecNode.properties()) {
                    if (entry.getValue().isArray()) {
                        List<Double> vec = new ArrayList<>();
                        for (JsonNode v : entry.getValue()) {
                            vec.add(v.asDouble(0.0));
                        }
                        vectors.put(entry.getKey(), List.copyOf(vec));
                    }
                }
            }

            this.current = new OfflineModelArtifact(
                    version, datasetType, true,
                    Map.copyOf(popularity), Map.copyOf(itemCf), Map.copyOf(vectors));
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    public void resetToBaseline() {
        this.current = OfflineModelArtifact.BASELINE;
    }

    public double popularityPrior(String recordingId) {
        Double val = current.popularity().get(recordingId);
        return val == null ? 0.45 : val;
    }

    public double itemCfAffinity(String candidateId, Map<String, Double> userItemScores) {
        if (userItemScores == null || userItemScores.isEmpty()) return 0.5;
        Map<String, Double> neighbors = current.itemCfNeighbors().get(candidateId);
        if (neighbors == null || neighbors.isEmpty()) return 0.5;
        double weighted = 0.0;
        double denom = 0.0;
        for (var e : userItemScores.entrySet()) {
            double sim = neighbors.getOrDefault(e.getKey(), 0.0);
            if (sim > 0.0) {
                weighted += sim * Math.max(-1.0, Math.min(1.5, e.getValue()));
                denom += sim;
            }
        }
        if (denom <= 1e-6) return 0.5;
        // Shrinkage denominator (lambda = 1.5) prevents a single weak noisy neighbor from outscoring strong cluster matches
        return clamp01(0.5 + 0.45 * Math.tanh(weighted / (denom + 1.5)));
    }

    public double vectorAffinity(String candidateId, Map<String, Double> userItemScores) {
        if (userItemScores == null || userItemScores.isEmpty()) return 0.5;
        List<Double> candVec = current.itemVectors().get(candidateId);
        if (candVec == null || candVec.isEmpty()) return 0.5;
        int dim = candVec.size();
        double[] centroid = new double[dim];
        double totalWeight = 0.0;
        for (var e : userItemScores.entrySet()) {
            if (e.getValue() <= 0.0) continue;
            List<Double> vec = current.itemVectors().get(e.getKey());
            if (vec == null || vec.size() != dim) continue;
            for (int i = 0; i < dim; i++) {
                centroid[i] += vec.get(i) * e.getValue();
            }
            totalWeight += e.getValue();
        }
        if (totalWeight <= 1e-6) return 0.5;
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < dim; i++) {
            double a = centroid[i] / totalWeight;
            double b = candVec.get(i);
            dot += a * b;
            normA += a * a;
            normB += b * b;
        }
        if (normA <= 1e-9 || normB <= 1e-9) return 0.5;
        double cos = dot / (Math.sqrt(normA) * Math.sqrt(normB));
        return clamp01((cos + 1.0) / 2.0);
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }
}
