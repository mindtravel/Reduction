package com.mindtravel.reduction.buildlogic;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.DuplicatesStrategy;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

/** Android owns this copy; shared producers retain their root-project output directories. */
public abstract class StageWebAssets extends DefaultTask {
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getAssetDirectories();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    @TaskAction
    public void stage() throws IOException {
        Set<File> sources = getAssetDirectories().getFiles();
        if (sources.isEmpty()) {
            throw new GradleException("Android Web staging requires generated asset directories");
        }
        Path output = getOutputDirectory().get().getAsFile().getCanonicalFile().toPath();
        for (File source : sources) {
            if (!source.isDirectory()) {
                throw new GradleException("Missing generated Web directory: " + source);
            }
            Path input = source.getCanonicalFile().toPath();
            if (input.startsWith(output) || output.startsWith(input)) {
                throw new GradleException("Android Web staging must not overlap a shared producer: " + input);
            }
        }
        getFileSystemOperations().sync(spec -> {
            spec.from(getAssetDirectories());
            spec.into(getOutputDirectory());
            spec.setDuplicatesStrategy(DuplicatesStrategy.FAIL);
        });
    }
}

