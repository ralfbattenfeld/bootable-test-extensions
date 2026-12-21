package io.github.ralfbattenfeld.test.bootable.extension;

import lombok.Builder;
import lombok.Data;
import lombok.Generated;
import lombok.experimental.Accessors;

@Data
@Builder
@Accessors(prefix = "_", chain = true)
@Generated
public class BootableJarConfig {

    @Builder.Default
    private String _bootableJar = "";

    @Builder.Default
    private String _deployment = "";

    @Builder.Default
    private String _cliScript = "";

    @Builder.Default
    private String _propertiesFile = "";

    @Builder.Default
    private String _jvmArgs = "";

    @Builder.Default
    private String _serverArgs = "";

    @Builder.Default
    private String _installDir = "";

    @Builder.Default
    private String _bindAddress = "";

    @Builder.Default
    private String _javaHome = "";

    private int _portOffset;

    private int _managementPort;

    private int _debugPort;

    private int _startupTimeout;

    private int _shutdownTimeout;

    private boolean _skipShutdown;

    private boolean _rebuild;

    @Builder.Default
    private boolean _continueIfStarted = true;

    @Builder.Default
    private boolean _waitRemainingStartupTime = true;

    @Builder.Default
    private boolean _cleanInstallDirBeforeStart = true;

    private boolean _shutdownIfStarted;

    private boolean _shutdownOnly;

    private boolean _isReloading;

    private boolean _isParallel;

}
