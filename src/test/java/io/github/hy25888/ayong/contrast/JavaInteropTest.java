package io.github.hy25888.ayong.contrast;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class JavaInteropTest {

    @Test
    void canUseCoreApiFromJava() {
        ContrastFlow flow = new ContrastFlow();
        flow.learn("我");
        flow.learn("喜欢", "我");
        flow.learn("你", "喜欢", "我");

        List<Prediction> predictions = flow.predict("我");
        assertTrue(predictions.stream().anyMatch(item -> "喜欢".equals(item.getText())));

        flow.setLexicon(word -> word.equals("喜欢你"));
        flow.learn("我");
        flow.learn("喜欢", "我");
        flow.learn("你", "喜欢", "我");
        assertTrue(flow.predict("我").stream().anyMatch(item -> "喜欢你".equals(item.getText())));
    }
}
