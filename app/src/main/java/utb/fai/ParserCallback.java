package utb.fai;

import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Analyzes one HTML page; all per-page data stays local to the worker. */
final class ParserCallback {
    private static final Pattern WORD = Pattern.compile("\\p{L}[\\p{L}\\p{M}]*");

    record PageResult(int depth, URI finalURI, Map<String, Long> words, List<URI> links) { }

    static PageResult analyze(URIinfo page, ConcurrentHashMap<URI, Boolean> analyzedURIs,
                              int debugLevel) {
        Map<String, Long> words = new HashMap<>();
        List<URI> links = new ArrayList<>();
        URI finalURI = null;
        try {
            if (debugLevel > 0) System.err.println("Analyzing " + page.uri);
            if (analyzedURIs.containsKey(page.uri)) return new PageResult(page.depth, page.uri, words, links);
            // Jsoup reads the charset from HTTP headers or HTML metadata automatically.
            Connection.Response response = Jsoup.connect(page.uri.toString())
                    .userAgent("Mozilla/5.0 (compatible; UTB-WebCrawler/1.0)")
                    .timeout(8000)
                    .maxBodySize(4 * 1024 * 1024)
                    .followRedirects(true)
                    .execute();
            Document document = response.parse();
            finalURI = App.normalize(response.url().toURI());
            if (finalURI == null || analyzedURIs.putIfAbsent(finalURI, Boolean.TRUE) != null) {
                return new PageResult(page.depth, finalURI, words, links);
            }
            // Remove elements that do not contribute visible text (or visible links).
            document.select("script,style,noscript,template,head,[hidden],input[type=hidden]").remove();
            for (Element element : document.select("[style]")) {
                String style = element.attr("style").toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
                if (style.contains("display:none") || style.contains("visibility:hidden")) element.remove();
            }
            for (Element element : document.select("a[href],area[href],frame[src],iframe[src]")) {
                String attribute = element.hasAttr("href") ? "href" : "src";
                try {
                    URI link = App.normalize(URI.create(element.absUrl(attribute)));
                    if (link != null) links.add(link);
                } catch (IllegalArgumentException ignored) {
                    // A malformed link must not stop analysis of the current page.
                }
            }
            Element body = document.body();
            if (body != null) {
                Matcher matcher = WORD.matcher(body.text().toLowerCase(Locale.ROOT));
                while (matcher.find()) words.merge(matcher.group(), 1L, Long::sum);
            }
            if (debugLevel > 1) System.err.println("Found " + links.size() + " links on " + page.uri);
        } catch (IOException | java.net.URISyntaxException | IllegalArgumentException ex) {
            System.err.println("Cannot analyze " + page.uri + ": " + ex.getMessage());
        }
        return new PageResult(page.depth, finalURI, words, links);
    }
}
