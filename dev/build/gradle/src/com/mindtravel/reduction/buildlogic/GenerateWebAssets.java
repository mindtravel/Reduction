package com.mindtravel.reduction.buildlogic;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.tasks.Exec;
import org.gradle.api.tasks.OutputDirectory;

/** A shared producer. Android consumes its output through a separate StageWebAssets task. */
public abstract class GenerateWebAssets extends Exec {
    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();
}
