package io.github.joe830507.mercato;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

@SpringBootApplication
public class MercatoApplication {

    public static void main(String[] args) {
        ConfigurableApplicationContext context = SpringApplication.run(MercatoApplication.class, args);
        // The staff import is a one-off command: it has finished by now, so do not keep serving.
        if (context.getEnvironment().getProperty("mercato.iam.staff-import.enabled", Boolean.class, false)) {
            System.exit(SpringApplication.exit(context));
        }
    }
}
