import com.sun.source.util.JavacTask;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/** Render declarations from both snapshots in one parse, without resolving or compiling the project. */
public class JavaDeclarations {
	public static void main(String[] args) throws Exception {
		var compiler = ToolProvider.getSystemJavaCompiler();
		if (Runtime.version().feature() != 17 || compiler == null) {
			throw new IllegalStateException("Use JDK 17 for the declaration comparison");
		}
		System.out.println(compiler.name() + " " + Runtime.version());
		var diagnostics = new DiagnosticCollector<JavaFileObject>();
		try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8);
				var inputs = Files.walk(Path.of(args[0]))) {
			var paths = inputs.filter(path -> path.toString().endsWith(".java")).toList();
			var task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"), null,
					files.getJavaFileObjectsFromPaths(paths));
			for (var unit : task.parse()) {
				// Printing the whole compilation unit also prints Javadoc. Keep comments in the raw diff.
				var declarations = new ArrayList<String>();
				if (unit.getModule() != null) declarations.add(unit.getModule().toString());
				if (unit.getPackage() != null) declarations.add(unit.getPackage().toString());
				unit.getImports().forEach(tree -> declarations.add(tree.toString()));
				unit.getTypeDecls().forEach(tree -> declarations.add(tree.toString()));
				Files.write(directory(unit.getSourceFile()).resolve("declarations"), declarations);
			}
			for (var problem : diagnostics.getDiagnostics()) {
				if (problem.getKind() == Diagnostic.Kind.ERROR) {
					Files.writeString(directory(problem.getSource()).resolve("error"),
							"line " + problem.getLineNumber() + " " + problem.getMessage(Locale.ROOT));
				}
			}
		}
	}

	private static Path directory(JavaFileObject source) {
		return Path.of(source.toUri()).getParent();
	}
}
