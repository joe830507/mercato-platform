package io.github.joe830507.mercato;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

@SpringBootApplication
public class MercatoApplication {

    public static void main(String[] args) {
        ConfigurableApplicationContext context = SpringApplication.run(MercatoApplication.class, args);
        // The staff import is a one-off command: it has finished by now, so do not keep serving.
        if (ranStaffImport(context)) {
            System.exit(SpringApplication.exit(context));
        }
    }

    /**
     * Asks for the bean instead of reading the property again, so this can never disagree with whether the import ran.
     */
    static boolean ranStaffImport(ApplicationContext context) {
        return context.containsBean("staffImportRunner");
    }
}
