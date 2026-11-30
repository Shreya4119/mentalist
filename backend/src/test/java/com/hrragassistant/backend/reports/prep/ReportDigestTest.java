package com.hrragassistant.backend.reports.prep;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class ReportDigestTest {

    /** 30 pages: prose and charts, an income statement on page 27 and a balance sheet on page 28. */
    private static String update() {
        StringBuilder t = new StringBuilder();
        for (int p = 1; p <= 30; p++) {
            t.append("[Page ").append(p).append("]\n");
            if (p == 27) {
                t.append("STATEMENT OF OPERATIONS\nIn millions of USD\nTotal revenues 28,095 24,901 28,046\n"
                        + "Income from operations 1,624 1,409 718\nNet income attributable to common stockholders 1,373 840 787\n");
            } else if (p == 28) {
                t.append("BALANCE SHEET\nIn millions of USD\nTotal current assets 64,653 68,642 70,402\n"
                        + "Total assets 133,735 137,806 157,517\nTotal current liabilities 31,290 31,714 40,492\n"
                        + "Total liabilities 53,019 54,941 67,628\nTotal stockholders' equity 79,970 82,137 89,135\n"
                        + "(1) Includes finance leases.\n");
            } else {
                for (int l = 0; l < 25; l++) {
                    t.append("We continued to scale production and expanded our product roadmap across regions this quarter.\n");
                }
                t.append("Deliveries 497,099 vehicles up 7% year on year\n");
            }
            t.append('\n');
        }
        return t.toString();
    }

    @Test
    void keepsEveryStatementLineAndDropsTheProse() {
        String text = update();
        List<String> notes = new ArrayList<>();
        String d = ReportDigest.digest(text, 2500, notes);
        assertThat(d.length()).isLessThanOrEqualTo(2500);
        assertThat(d).contains("[Page 27]").contains("Total revenues 28,095 24,901 28,046")
                .contains("[Page 28]").contains("Total assets 133,735 137,806 157,517").contains("Total liabilities 53,019");
        assertThat(d).doesNotContain("(1) Includes finance leases"); // footnotes go
        assertThat(d.split("We continued to scale production", -1).length - 1).isLessThanOrEqualTo(8); // only a short excerpt of prose
        assertThat(notes).singleElement().asString().contains("condensed to its figure lines");
    }

    @Test
    void statementPagesAreRecognisedEvenWithSpacedOutTitles() {
        assertThat(ReportDigest.statementScore("B A L A N C E S H E E T\nTotal assets 1 2\nTotal liabilities 1 2\nTotal current assets 1 2"))
                .isGreaterThanOrEqualTo(19);
        assertThat(ReportDigest.statementScore("Our people make the difference.")).isZero();
    }
}
