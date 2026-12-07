package io.github.ralfbattenfeld.test.bootable.extension.api;

import java.util.Properties;

public interface ITestBootableExtension {

    void start(final Properties properties);

    void stop();

}
