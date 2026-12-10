package com.dyrnq.kyuubi.command;

import com.dyrnq.kyuubi.dto.KyuubiConfigSection;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.Strings;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import picocli.CommandLine;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scrapes the MySQL Connector/J connection properties from the Connector/J
 * Developer Guide, section "6.3 Configuration Properties".
 * <p>
 * The guide publishes the properties in two places:
 * <ul>
 *   <li>an index page
 *       ({@code connector-j-reference-configuration-properties.html}) that
 *       carries one categorized table per category
 *       ({@code Table 6.1 Authentication Properties} .. {@code Table 6.18 X
 *       Protocol and X DevAPI Properties}) with the columns
 *       {@code Name | Default Value | Since Version};</li>
 *   <li>one detail page per category
 *       ({@code connector-j-connp-props-*.html}, sections 6.3.1 .. 6.3.18)
 *       that adds the long description of every property plus the same
 *       {@code Default Value} / {@code Since Version} metadata.</li>
 * </ul>
 * The index page is the entry point: it links to every detail page, so the
 * list of pages is discovered from the document instead of being hard-coded.
 * <p>
 * MySQL publishes a single Connector/J documentation tree - there is no
 * {@code /doc/connector-j/8.0/en/} style tree for older releases (they all
 * 404). When a concrete release is requested the versioned tree is tried
 * first; if it does not exist the current tree is used and the properties are
 * filtered with the {@code Since Version} column, which records the release
 * that introduced each property.
 */
@CommandLine.Command(name = "mysql", aliases = {"my", "cj"}, description = "MySQL Connector/J")

@Slf4j
public class MysqlConfig extends CommonOptions implements Callable<Integer> {
    @CommandLine.Option(names = {"-n", "--no-section"}, description = "")
    boolean noSection;

    @CommandLine.Option(names = {"-ver", "-fv", "--mysql-version"}, description = "connector/j version e.g. 8.0.33, 26.10, current", defaultValue = "current")
    String mysqlVersion;

    @CommandLine.Option(names = {"-f", "--format"}, description = "format", defaultValue = "json")
    String format;

    private static final int TIMEOUT = 60 * 1000;

    /**
     * Root of the Connector/J documentation. Only one tree is published
     * ({@code en/}); the versioned trees under {@code /doc/connector-j/<ver>/en/}
     * do not exist for any release.
     */
    private static final String DOC_ROOT = "https://dev.mysql.com/doc/connector-j/";
    private static final String CURRENT_TREE = "en/";
    private static final String INDEX_PAGE = "connector-j-reference-configuration-properties.html";

    private static final String COL_NAME = "Name";
    private static final String COL_DEFAULT = "Default Value";
    private static final String COL_SINCE = "Since Version";
    private static final String COL_DESC = "Description";

    /**
     * dev.mysql.com answers with 403 to every browser alike user agent (the
     * guide is meant to be read, not scraped) and only serves the documented
     * command line clients. The default agent of the JDK is accepted, so the
     * scraper identifies itself the same way.
     */
    private static final String USER_AGENT = "Java/" + System.getProperty("java.version", "21");

    /**
     * The docs separate the section number and its title with a non-breaking
     * space ("6.3.2&nbsp;Connection") and caption the tables with
     * "Table&nbsp;6.1&nbsp;Authentication&nbsp;Properties", so every
     * extracted text is normalized.
     */
    private static String clean(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("[\\s\\p{Z}]+", " ").trim();
    }

    /**
     * Extracts the numeric part of a version string. Connector/J versions
     * start with the MySQL server version they were shipped with
     * ("1.1", "3.0.10", "5.1.25", "8.0.33", "9.1.0") and moved to their own
     * cadence with "26.10".
     */
    private static final Pattern VERSION_NUM = Pattern.compile("(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?");

    private static int[] parseVersion(String version) {
        if (version == null) {
            return null;
        }
        Matcher matcher = VERSION_NUM.matcher(version.trim());
        if (!matcher.find()) {
            return null;
        }
        int[] parsed = new int[]{0, 0, 0};
        for (int i = 1; i <= 3; i++) {
            String group = matcher.group(i);
            parsed[i - 1] = group == null ? 0 : Integer.parseInt(group);
        }
        return parsed;
    }

    /**
     * Number of components of the requested version: "8" -&gt; 1, "26.10" -&gt; 2,
     * "8.0.33" -&gt; 3. Only the components that are actually given take part in
     * the comparison, so "8.0" matches every 8.0.x release.
     */
    private static int versionParts(String version) {
        if (version == null || version.isBlank()) {
            return 0;
        }
        int parts = 0;
        for (String part : version.trim().split("\\.")) {
            if (!part.isEmpty()) {
                parts++;
            }
        }
        return Math.min(parts, 3);
    }

    /**
     * Whether a property that was introduced in {@code since} exists in the
     * requested release. "all versions" properties always exist.
     */
    private static boolean availableSince(String since, int[] target, int targetParts) {
        if (since == null || since.isBlank() || Strings.CI.equals(since.trim(), "all versions")) {
            return true;
        }
        int[] introduced = parseVersion(since);
        if (introduced == null || target == null) {
            return true;
        }
        for (int i = 0; i < targetParts; i++) {
            if (introduced[i] != target[i]) {
                return introduced[i] < target[i];
            }
        }
        return true;
    }

    /**
     * Fetch a page, returning null when it does not exist (404) so the caller
     * can fall back to another tree.
     */
    private Document fetch(String url) throws IOException {
        Connection.Response response = applyProxy(Jsoup.connect(url))
                .userAgent(USER_AGENT)
                .ignoreHttpErrors(true)
                .followRedirects(true)
                .timeout(TIMEOUT)
                .execute();
        if (response.statusCode() != 200) {
            log.info("mysql : {} returned HTTP {}", url, response.statusCode());
            return null;
        }
        return response.parse();
    }

    /**
     * The properties of one detail page: the long description plus the
     * metadata rows (Default Value / Since Version) of every property.
     */
    private static class Property {
        String description = "";
        String since = "";
        String defaultValue = "";
    }

    /**
     * A parsed detail page (one "6.3.x Category" section).
     */
    private static class DetailPage {
        String sectionName = "";
        Map<String, Property> properties = new LinkedHashMap<>();
    }

    /**
     * Parse one detail page (a "6.3.x Category" section).
     */
    private DetailPage parseDetailPage(Document doc) {
        DetailPage detail = new DetailPage();

        Element title = doc.selectFirst("h3.title");
        if (title != null) {
            detail.sectionName = clean(title.text());
        }

        for (Element li : doc.select("li.listitem")) {
            Element option = li.selectFirst("code.option");
            if (option == null) {
                continue;
            }
            String name = clean(option.text());
            if (name.isEmpty()) {
                continue;
            }

            Property property = new Property();
            StringBuilder description = new StringBuilder();
            for (Element child : li.children()) {
                if (!"p".equalsIgnoreCase(child.tagName())) {
                    continue;
                }
                // the first paragraph carries the property name itself
                if (child.select("code.option").isEmpty()) {
                    String text = clean(child.text());
                    if (!text.isEmpty()) {
                        if (description.length() > 0) {
                            description.append(' ');
                        }
                        description.append(text);
                    }
                }
            }
            property.description = description.toString();

            for (Element row : li.select("div.informaltable tr")) {
                Element th = row.selectFirst("th");
                Element td = row.selectFirst("td");
                if (th == null || td == null) {
                    continue;
                }
                String label = clean(th.text());
                String value = clean(td.text());
                if (Strings.CI.equals("Since Version", label)) {
                    property.since = value;
                } else if (Strings.CI.equals("Default Value", label)) {
                    property.defaultValue = value;
                }
            }

            detail.properties.put(name, property);
        }

        log.info("mysql : section '{}' with {} properties", detail.sectionName, detail.properties.size());
        return detail;
    }

    @Override
    public Integer call() throws Exception {
        boolean current = Strings.CI.equals("current", mysqlVersion) || Strings.CI.equals("latest", mysqlVersion);

        // The versioned trees do not exist today, but try them first so the
        // command keeps working when MySQL starts publishing them.
        List<String> trees = new ArrayList<>();
        if (!current) {
            trees.add(mysqlVersion.trim() + "/" + CURRENT_TREE);
        }
        trees.add(CURRENT_TREE);

        Document index = null;
        String tree = null;
        boolean versionedTree = false;
        for (String candidate : trees) {
            index = fetch(DOC_ROOT + candidate + INDEX_PAGE);
            if (index != null) {
                tree = candidate;
                versionedTree = !CURRENT_TREE.equals(candidate);
                break;
            }
        }
        if (index == null) {
            log.error("mysql : could not fetch {}", DOC_ROOT + INDEX_PAGE);
            return 100;
        }

        // When the versioned tree is missing the current guide is scraped and
        // the properties are filtered by the release that introduced them.
        boolean filterBySince = !current && !versionedTree;
        int[] target = filterBySince ? parseVersion(mysqlVersion) : null;
        int targetParts = filterBySince ? versionParts(mysqlVersion) : 0;
        if (filterBySince) {
            log.info("mysql : no documentation tree for {}, filtering the current guide by 'Since Version' <= {}",
                    mysqlVersion, mysqlVersion);
        }

        List<KyuubiConfigSection> result = new ArrayList<>();
        Map<String, DetailPage> detailCache = new LinkedHashMap<>();

        for (Element block : index.select("div.table")) {
            Element captionElement = block.selectFirst("p.title");
            Element table = block.selectFirst("table");
            if (captionElement == null || table == null) {
                continue;
            }
            String caption = clean(captionElement.text());

            List<Element> rows = new ArrayList<>();
            for (Element row : table.select("tr")) {
                // the header row carries <th>, the data rows <td>
                if (row.select("th").isEmpty()) {
                    rows.add(row);
                }
            }
            if (rows.isEmpty()) {
                continue;
            }

            // Every row links to the detail page of its category, which is
            // how the detail pages are discovered.
            String detailPage = null;
            for (Element row : rows) {
                Element link = row.selectFirst("a[href]");
                if (link == null) {
                    continue;
                }
                String href = link.attr("href");
                int hash = href.indexOf('#');
                String file = hash >= 0 ? href.substring(0, hash) : href;
                if (!file.isEmpty()) {
                    detailPage = file;
                    break;
                }
            }
            if (detailPage == null) {
                continue;
            }

            DetailPage detail = detailCache.get(detailPage);
            if (detail == null) {
                Document detailDoc = fetch(DOC_ROOT + tree + detailPage);
                if (detailDoc == null) {
                    log.warn("mysql : could not fetch {}", DOC_ROOT + tree + detailPage);
                    continue;
                }
                detail = parseDetailPage(detailDoc);
                detailCache.put(detailPage, detail);
            }
            String sectionName = detail.sectionName.isEmpty() ? caption : detail.sectionName;

            List<Map<String, String>> list = new LinkedList<>();
            for (Element row : rows) {
                Elements cells = row.select("td");
                if (cells.size() < 3) {
                    continue;
                }
                String name = clean(cells.get(0).text());
                if (name.isEmpty()) {
                    continue;
                }
                String defaultValue = clean(cells.get(1).text());
                String since = clean(cells.get(2).text());

                Property property = detail.properties.get(name);
                if (property != null) {
                    if (!property.defaultValue.isEmpty()) {
                        defaultValue = property.defaultValue;
                    }
                    if (!property.since.isEmpty()) {
                        since = property.since;
                    }
                }

                if (filterBySince && !availableSince(since, target, targetParts)) {
                    continue;
                }

                Map<String, String> rowMap = new LinkedHashMap<>();
                rowMap.put(COL_NAME, name);
                rowMap.put(COL_DEFAULT, defaultValue);
                rowMap.put(COL_SINCE, since);
                rowMap.put(COL_DESC, property == null ? "" : property.description);
                list.add(rowMap);
            }

            if (!list.isEmpty()) {
                result.add(new KyuubiConfigSection(sectionName, list));
            }
        }

        if (result.isEmpty()) {
            log.error("mysql : no configuration properties were found");
            return 100;
        }

        Gson gson = new GsonBuilder().setPrettyPrinting().create();
        if (Strings.CI.equals("json", format)) {
            if (noSection) {
                List<Map<String, String>> noSectionList = new LinkedList<>();
                for (KyuubiConfigSection kyuubiConfigSection : result) {
                    noSectionList.addAll(kyuubiConfigSection.getList());
                }
                System.out.println(gson.toJson(noSectionList));
            } else {
                System.out.println(gson.toJson(result));
            }
        }
        if (Strings.CI.equals("conf", format)) {
            for (KyuubiConfigSection kyuubiConfigSection : result) {
                if (!noSection) {
                    System.out.println("#" + kyuubiConfigSection.getName());
                }
                kyuubiConfigSection.getList().forEach(c -> {
                    String value = c.get(COL_DEFAULT);
                    // "-" is how the guide spells "no default", a properties
                    // file must not carry it as a value
                    if ("-".equals(value)) {
                        value = "";
                    }
                    System.out.println(c.get(COL_NAME) + "=" + value);
                });
            }
        }

        return 0;
    }
}
