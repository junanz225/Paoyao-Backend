package com.zhaojunan.paoyao_backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class PaoyaoBackendApplication {

	public static void main(String[] args) {
		SpringApplication.run(PaoyaoBackendApplication.class, args);
	}

}
