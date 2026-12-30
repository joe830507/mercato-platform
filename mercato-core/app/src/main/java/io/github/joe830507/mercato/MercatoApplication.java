package io.github.joe830507.mercato;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

@SpringBootApplication
public class MercatoApplication {

    public static void main(String[] args) {
        ConfigurableApplicationContext context = SpringApplication.run(MercatoApplication.class, args);
        // One-off commands have finished by now, so do not keep serving.
        if (ranOneOffCommand(context)) {
            System.exit(SpringApplication.exit(context));
        }
    }

    /**
     * Asks for the bean instead of reading the property again, so this can never disagree with whether a command ran.
     */
    static boolean ranOneOffCommand(ApplicationContext context) {
        return context.containsBean("staffImportRunner") || context.containsBean("bootstrapRunner");
    }
}
