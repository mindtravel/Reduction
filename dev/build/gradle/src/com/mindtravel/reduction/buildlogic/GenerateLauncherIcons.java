package com.mindtravel.reduction.buildlogic;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.Exec;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.OutputFile;

/** Supplies the same skin set as generated resources and a manifest overlay. */
public abstract class GenerateLauncherIcons extends Exec {
    @OutputDirectory
    public abstract DirectoryProperty getResourcesDirectory();

    @OutputFile
    public abstract RegularFileProperty getManifestFile();
}
