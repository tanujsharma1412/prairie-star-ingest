package com.prairiestar.ingest.api;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import com.prairiestar.ingest.store.StatusStore;
import com.prairiestar.ingest.web.Caller;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

/** A plain page of counts, so an operator can see whether the data is fresh and complete. */
@RestController
public class AdminController {

    private final StatusStore status;

    public AdminController(StatusStore status) {
        this.status = status;
    }

    @GetMapping(path = "/admin", produces = MediaType.TEXT_HTML_VALUE + ";charset=UTF-8")
    public String page(@RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        caller.requireAdmin();
        String tenant = caller.tenant();
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Ingest status</title>
                <style>
                :root { color-scheme: light dark; }
                body { font: 16px/1.5 system-ui, sans-serif; max-width: 40rem; margin: 2rem auto; padding: 0 1rem; }
                table { width: 100%%; border-collapse: collapse; margin: 0 0 2rem; }
                caption { text-align: left; font-weight: 600; font-size: 1.1rem; padding: .5rem 0; }
                th, td { padding: .4rem 0; border-bottom: 1px solid color-mix(in srgb, currentColor 20%%, transparent); }
                th { text-align: left; font-weight: 400; }
                td { text-align: right; font-variant-numeric: tabular-nums; }
                </style>
                </head>
                <body>
                <h1>Ingest status: %s</h1>
                <p>%s</p>
                %s%s%s%s
                </body>
                </html>
                """.formatted(HtmlUtils.htmlEscape(tenant), freshness(status.snapshot(tenant), status.newestV2Record(tenant)),
                table("Totals", status.totals(tenant)),
                table("People to call, by care manager", status.callsByManager(tenant)),
                table("Why people are left off the call list", status.exclusions(tenant)),
                table("Flags to check", status.flags(tenant)));
    }

    private static String freshness(StatusStore.Snapshot snapshot, String newestV2) {
        String v2 = newestV2.isEmpty() ? "" : " Newest v2 record: " + HtmlUtils.htmlEscape(newestV2) + ".";
        if (snapshot.date() == null) {
            return "No member list has been loaded yet." + v2;
        }
        long days = ChronoUnit.DAYS.between(snapshot.date(), LocalDate.now(ZoneOffset.UTC));
        return "Newest member list: %s (%d days old), %d of %d pages received.".formatted(
                snapshot.date(), days, snapshot.pagesReceived(), snapshot.pagesExpected()) + v2;
    }

    private static String table(String title, Map<String, Integer> counts) {
        if (counts.isEmpty()) {
            return "";
        }
        StringBuilder html = new StringBuilder("<table><caption>").append(title).append("</caption>\n");
        counts.forEach((name, count) -> html.append("<tr><th scope=\"row\">")
                .append(HtmlUtils.htmlEscape(name.replace('_', ' '))).append("</th><td>").append(count).append("</td></tr>\n"));
        return html.append("</table>\n").toString();
    }
}
