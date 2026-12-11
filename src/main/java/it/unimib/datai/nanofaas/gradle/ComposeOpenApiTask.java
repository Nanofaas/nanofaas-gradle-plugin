package it.unimib.datai.nanofaas.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import java.io.File;
import java.nio.file.Path;
import java.util.LinkedHashMap;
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

    @Input
    public abstract ListProperty<String> getModuleIds();

    @Internal
    public abstract MapProperty<File, String> getDiscoveredOwners();

    public record Fragment(File file) {
        @InputFile
        @PathSensitive(PathSensitivity.NONE)
        public File getFile() {
            return file;
        }
    }

    /** Each ID gets its own Gradle fingerprint, even when every input is named openapi.yaml. */
    @Nested
    public Map<String, Fragment> getModuleFragments() {
        Map<File, String> owners = getDiscoveredOwners().get();
        Map<String, File> byId = new LinkedHashMap<>();
        for (File file : getFragments()) {
            byId.put(owners.getOrDefault(file, file.getParentFile().getName()), file);
        }
        Map<String, Fragment> selected = new LinkedHashMap<>();
        for (String id : getModuleIds().get()) {
            File file = byId.get(id);
            if (file == null) {
                throw new IllegalStateException("No OpenAPI fragment found for module '" + id + "'");
            }
            selected.put(id, new Fragment(file));
        }
        return selected;
    }

    @OutputFile
    public abstract RegularFileProperty getOutputFile();

    @TaskAction
    void compose() {
        Map<String, Path> fragments = new LinkedHashMap<>();
        getModuleFragments().forEach((id, fragment) -> fragments.put(id, fragment.file().toPath()));

        OpenApiComposer.compose(getCoreDocument().get().getAsFile().toPath(), fragments,
                getOutputFile().get().getAsFile().toPath());
    }
}
