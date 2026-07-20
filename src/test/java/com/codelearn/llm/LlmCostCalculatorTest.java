package com.codelearn.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/**
 * Plain unit test (no Spring context) for the pure {@code estimate} function (design doc
 * week4-generation-async.md §2.f, Week 4c). Builds {@link LlmPricingProperties} by hand
 * rather than loading application.yml, so the assertions are independent of whatever the
 * real pricing defaults happen to be at any given time.
 */
class LlmCostCalculatorTest {

    @Test
    void computesInputPlusOutputCostForAKnownModel() {
        LlmCostCalculator calculator = calculatorWith("gpt-fake", "2.00", "10.00");

        // 500,000 input tokens * $2/1M = $1.00; 100,000 output tokens * $10/1M = $1.00
        BigDecimal cost = calculator.estimate("gpt-fake", 500_000, 100_000);

        assertThat(cost).isEqualByComparingTo("2.000000");
    }

    @Test
    void computesInputOnlyCostWhenOutputTokensAreNull() {
        // Embedding-style call (Voyage): only input tokens are ever reported.
        LlmCostCalculator calculator = calculatorWith("embed-fake", "0.18", null);

        BigDecimal cost = calculator.estimate("embed-fake", 1_000_000, null);

        assertThat(cost).isEqualByComparingTo("0.180000");
    }

    @Test
    void returnsZeroCostWhenBothTokenCountsAreNull() {
        LlmCostCalculator calculator = calculatorWith("gpt-fake", "2.00", "10.00");

        assertThat(calculator.estimate("gpt-fake", null, null)).isEqualByComparingTo("0.000000");
    }

    @Test
    void returnsNullForAnUnknownModelInsteadOfFabricatingANumber() {
        LlmCostCalculator calculator = calculatorWith("gpt-fake", "2.00", "10.00");

        assertThat(calculator.estimate("some-other-model", 1000, 1000)).isNull();
    }

    @Test
    void returnsNullWhenModelIsNull() {
        LlmCostCalculator calculator = calculatorWith("gpt-fake", "2.00", "10.00");

        assertThat(calculator.estimate(null, 1000, 1000)).isNull();
    }

    @Test
    void ratesForDifferentPurposesAreLookedUpByModelIdNotByAnyNotionOfPurpose() {
        // LlmCostCalculator has no concept of "purpose" (FILE_SUMMARY/EMBEDDING/etc) --
        // every write site passes only (model, inputTokens, outputTokens). Two distinct
        // models priced differently must yield different costs for the same token counts.
        LlmCostCalculator calculator = new LlmCostCalculator(pricingWith(
                "haiku-fake", "1.00", "5.00",
                "sonnet-fake", "3.00", "15.00"));

        BigDecimal haikuCost = calculator.estimate("haiku-fake", 100_000, 100_000);
        BigDecimal sonnetCost = calculator.estimate("sonnet-fake", 100_000, 100_000);

        assertThat(haikuCost).isEqualByComparingTo("0.600000"); // (0.1+0.5)
        assertThat(sonnetCost).isEqualByComparingTo("1.800000"); // (0.3+1.5)
        assertThat(haikuCost).isNotEqualByComparingTo(sonnetCost);
    }

    private static LlmCostCalculator calculatorWith(String model, String inputPerMillion, String outputPerMillion) {
        LlmPricingProperties pricingProperties = new LlmPricingProperties();
        LlmPricingProperties.ModelPricing pricing = new LlmPricingProperties.ModelPricing();
        pricing.setInputPerMillionTokens(inputPerMillion == null ? null : new BigDecimal(inputPerMillion));
        pricing.setOutputPerMillionTokens(outputPerMillion == null ? null : new BigDecimal(outputPerMillion));
        pricingProperties.getModels().put(model, pricing);
        return new LlmCostCalculator(pricingProperties);
    }

    private static LlmPricingProperties pricingWith(String modelA, String inputA, String outputA,
                                                      String modelB, String inputB, String outputB) {
        LlmPricingProperties pricingProperties = new LlmPricingProperties();
        pricingProperties.getModels().put(modelA, modelPricing(inputA, outputA));
        pricingProperties.getModels().put(modelB, modelPricing(inputB, outputB));
        return pricingProperties;
    }

    private static LlmPricingProperties.ModelPricing modelPricing(String inputPerMillion, String outputPerMillion) {
        LlmPricingProperties.ModelPricing pricing = new LlmPricingProperties.ModelPricing();
        pricing.setInputPerMillionTokens(new BigDecimal(inputPerMillion));
        pricing.setOutputPerMillionTokens(new BigDecimal(outputPerMillion));
        return pricing;
    }
}
