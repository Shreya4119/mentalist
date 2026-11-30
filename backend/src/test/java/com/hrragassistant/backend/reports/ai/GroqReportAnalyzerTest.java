package com.hrragassistant.backend.reports.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class GroqReportAnalyzerTest {

    @Test
    void theAnswerShapeIsValidJsonThatMapsOntoTheExtraction() throws Exception {
        var x = AnalyzerSupport.parseExtraction(GroqReportAnalyzer.SKELETON);
        assertThat(x.figures()).isNotNull();
        assertThat(GroqReportAnalyzer.SKELETON).contains("\"totalAssets\"").contains("\"operatingCashFlow\"").hasSizeLessThan(2000);
    }

    @Test
    void readsTheJsonAnswerAndExplainsCutOffs() throws Exception {
        assertThat(GroqReportAnalyzer.readContent("{\"choices\":[{\"message\":{\"content\":\"{\\\"companyName\\\":\\\"X\\\"}\"},\"finish_reason\":\"stop\"}]}"))
                .isEqualTo("{\"companyName\":\"X\"}");
        assertThatThrownBy(() -> GroqReportAnalyzer.readContent("{\"choices\":[{\"message\":{\"content\":\"{\"},\"finish_reason\":\"length\"}]}"))
                .hasMessageContaining("cut off");
    }

    @Test
    void photosAreSentToAProviderThatCanSeeThem() {
        GroqReportAnalyzer groq = new GroqReportAnalyzer("key", "openai/gpt-oss-120b", "https://example.invalid", 10000);
        assertThatThrownBy(() -> groq.analyze(new ReportAnalyzer.Source("p.jpg", new byte[] {1}, "image/jpeg")))
                .hasMessageContaining("Analyse it with Gemini");
    }
}
