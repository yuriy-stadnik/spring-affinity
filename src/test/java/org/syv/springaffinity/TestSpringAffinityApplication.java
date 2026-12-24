package org.syv.springaffinity;

import org.springframework.boot.SpringApplication;

public class TestSpringAffinityApplication {

    public static void main(String[] args) {
        SpringApplication.from(SpringAffinityApplication::main)
                .with(TestcontainersConfiguration.class)
                .run(args);
    }

}
