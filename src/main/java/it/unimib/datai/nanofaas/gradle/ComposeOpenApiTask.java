package it.unimib.datai.nanofaas.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import java.io.File;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Composes the core OpenAPI document with the fragments of the selected control-plane modules. */
@CacheableTask
public abstract class ComposeOpenApiTask extends DefaultTask {

    @InputFile
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract RegularFileProperty getCoreDocument();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getFragments();

    /** The module owning each fragment, in the order of {@link #getFragments()}: directory names are not IDs. */
    @Input
    public abstract ListProperty<String> getModuleIds();

    @OutputFile
    public abstract RegularFileProperty getOutputFile();

    @TaskAction
    void compose() {
        List<File> files = List.copyOf(getFragments().getFiles());
        List<String> moduleIds = getModuleIds().get();
        if (files.size() != moduleIds.size()) {
            throw new IllegalStateException("OpenAPI fragments " + files + " do not match modules " + moduleIds);
        }

        Map<String, Path> fragments = new LinkedHashMap<>();
        for (int index = 0; index < moduleIds.size(); index++) {
            fragments.put(moduleIds.get(index), files.get(index).toPath());
        }

        OpenApiComposer.compose(getCoreDocument().get().getAsFile().toPath(), fragments,
                getOutputFile().get().getAsFile().toPath());
    }
}
