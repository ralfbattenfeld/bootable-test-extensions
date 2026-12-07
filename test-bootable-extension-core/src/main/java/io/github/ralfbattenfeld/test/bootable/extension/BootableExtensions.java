package io.github.ralfbattenfeld.test.bootable.extension;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.*;

@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.TYPE, ElementType.METHOD })
@Documented
@Inherited
@ExtendWith(BootableJunit5Runner.class)
public @interface BootableExtensions {

    BootableExtension[] value() default {};

}
