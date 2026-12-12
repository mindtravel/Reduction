package com.mindtravel.reduction.buildlogic;

import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.tasks.wrapper.Wrapper;

/** Exposes shared task types and keeps wrapper regeneration in the build-tool directory. */
public final class ReductionBuildPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        if (project == project.getRootProject()) {
            project.getTasks().withType(Wrapper.class).configureEach(wrapper -> {
                wrapper.setScriptFile(project.file("gradlew"));
                wrapper.setJarFile(project.file("dev/build/gradle/wrapper/gradle-wrapper.jar"));
            });
        }
    }
}
