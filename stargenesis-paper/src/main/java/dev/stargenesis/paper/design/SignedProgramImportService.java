package dev.stargenesis.paper.design;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramCompiler;
import dev.stargenesis.design.ProgramIR;
import dev.stargenesis.design.ProgramOrigin;
import dev.stargenesis.design.SignedDesignCodec;
import dev.stargenesis.design.TypedProgramDocument;
import dev.stargenesis.paper.program.ProgramStore;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/** Explicit licensed compilation into a private editable copy; never executes a program. */
final class SignedProgramImportService {
    private final Source imports;
    private final Destination programs;

    SignedProgramImportService(SignedDesignPackageStore imports, ProgramStore programs) {
        this(imports::loadVerified, programs::createImported);
    }

    SignedProgramImportService(Source imports, Destination programs) {
        this.imports = Objects.requireNonNull(imports);
        this.programs = Objects.requireNonNull(programs);
    }

    TypedProgramDocument cloneProgram(UUID owner, DesignId sourceId, DesignId targetId) throws IOException {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(targetId, "targetId");
        if (sourceId.equals(targetId)) throw new IllegalArgumentException("Clone must use a new design ID");
        // Current trust is a snapshot; the source lock is released before compiling or saving.
        var verified = imports.load(owner, sourceId);
        if (!(verified.document() instanceof Program source))
            throw new IOException("Only signed programs can enter the program editor");
        SignedDesignCloneSupport.requireCloneLicense(owner, verified);
        var metadata = source.metadata();
        var origin = new ProgramOrigin(verified.publisherKeyId(), metadata.author(), metadata.id(),
                metadata.version(), verified.documentHash(), ProgramCompiler.IDENTITY, metadata.dependencies());
        // Translation is strict and bounded. Dependencies remain historical declarations only;
        // no resolver, interpreter, debugger, simulation, or live editor is invoked here.
        ProgramIR compiled = new ProgramCompiler().compile(source);
        return programs.create(owner, targetId, compiled, origin);
    }

    @FunctionalInterface interface Source {
        SignedDesignCodec.ImportedDesign load(UUID owner, DesignId id) throws IOException;
    }
    @FunctionalInterface interface Destination {
        TypedProgramDocument create(UUID owner, DesignId id, ProgramIR program, ProgramOrigin origin) throws IOException;
    }
}
