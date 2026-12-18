package utb.fai;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class App {
    private static final int DEFAULT_DEPTH = 2;
    private static final int THREAD_COUNT = Math.max(2,
            Math.min(16, Runtime.getRuntime().availableProcessors()));
    // Safety deadline for large or slow sites; return completed results instead of hanging.
    private static final long CRAWL_TIMEOUT_SECONDS = 120;

    public static void main(String[] args) {
        if (args.length == 0 || args.length > 3) {
            System.err.println("Usage: java -jar app-all.jar <URL> [maxDepth] [debugLevel]");
            return;
        }
        try {
            URI start = normalize(URI.create(args[0]));
            int maxDepth = args.length > 1 ? Integer.parseInt(args[1]) : DEFAULT_DEPTH;
            int debugLevel = args.length > 2 ? Integer.parseInt(args[2]) : 0;
            if (start == null || maxDepth < 0 || debugLevel < 0) {
                throw new IllegalArgumentException("Expected HTTP(S) URL and nonnegative parameters");
            }
            Map<String, Long> counts = crawl(start, maxDepth, debugLevel);
            counts.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                            .thenComparing(Map.Entry.comparingByKey()))
                    .limit(20)
                    .forEach(entry -> System.out.println(entry.getKey() + ";" + entry.getValue()));
        } catch (IllegalArgumentException ex) {
            System.err.println("Invalid parameters: " + ex.getMessage());
        }
    }

    private static Map<String, Long> crawl(URI start, int maxDepth, int debugLevel) {
        // Atomic putIfAbsent prevents duplicate scheduling even for shared links.
        ConcurrentHashMap<URI, Boolean> visitedURIs = new ConcurrentHashMap<>();
        ConcurrentHashMap<URI, Boolean> analyzedURIs = new ConcurrentHashMap<>();
        Map<String, Long> counts = new HashMap<>();
        List<URIinfo> foundURIs = new ArrayList<>();
        visitedURIs.put(start, Boolean.TRUE);
        foundURIs.add(new URIinfo(start, 0));

        ExecutorService executor = Executors.newFixedThreadPool(THREAD_COUNT, task -> {
            Thread worker = new Thread(task, "crawler-worker");
            worker.setDaemon(true);
            return worker;
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CRAWL_TIMEOUT_SECONDS);
        try {
            // Process breadth-first: a URL is always discovered at its shortest depth.
            // Each URL is a separate task executed by a worker, not a recursive call.
            while (!foundURIs.isEmpty()) {
                ExecutorCompletionService<ParserCallback.PageResult> completed =
                        new ExecutorCompletionService<>(executor);
                List<URIinfo> nextLevel = new ArrayList<>();
                int submitted = 0;
                int received = 0;
                // Keep the number of outstanding tasks bounded.
                while (received < foundURIs.size()) {
                    while (submitted < foundURIs.size() && submitted - received < THREAD_COUNT * 2
                            && System.nanoTime() < deadline) {
                        URIinfo page = foundURIs.get(submitted++);
                        completed.submit(() -> ParserCallback.analyze(page, analyzedURIs, debugLevel));
                    }
                    long remaining = deadline - System.nanoTime();
                    Future<ParserCallback.PageResult> future = remaining > 0
                            ? completed.poll(remaining, TimeUnit.NANOSECONDS) : completed.poll();
                    if (future == null) {
                        System.err.println("Crawl time limit reached; returning completed results.");
                        return counts;
                    }
                    received++;
                    try {
                        ParserCallback.PageResult result = future.get();
                        result.words().forEach((word, amount) -> counts.merge(word, amount, Long::sum));
                        if (result.finalURI() != null) {
                            visitedURIs.putIfAbsent(result.finalURI(), Boolean.TRUE);
                        }
                        if (result.depth() < maxDepth) {
                            for (URI link : result.links()) {
                                if (visitedURIs.putIfAbsent(link, Boolean.TRUE) == null) {
                                    nextLevel.add(new URIinfo(link, result.depth() + 1));
                                }
                            }
                        }
                    } catch (java.util.concurrent.ExecutionException ex) {
                        System.err.println("Page analysis failed: " + ex.getCause());
                    }
                }
                foundURIs = nextLevel;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            System.err.println("Crawl interrupted; returning completed results.");
        } finally {
            executor.shutdownNow();
        }
        return counts;
    }

    static URI normalize(URI uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null
                || uri.getRawUserInfo() != null) return null;
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return null;
        int port = uri.getPort();
        if ((scheme.equals("http") && port == 80) || (scheme.equals("https") && port == 443)) port = -1;
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        return URI.create(scheme + "://" + host + (port == -1 ? "" : ":" + port)
                + path + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery())).normalize();
    }
}
