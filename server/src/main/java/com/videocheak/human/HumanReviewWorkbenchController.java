package com.videocheak.human;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HumanReviewWorkbenchController {
    @GetMapping(value = "/review-workbench",
            produces = MediaType.TEXT_HTML_VALUE)
    public String page() throws IOException {
        return new ClassPathResource("human-review-workbench.html")
                .getContentAsString(StandardCharsets.UTF_8);
    }
}
