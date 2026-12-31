import tlc2.tool.impl.ModelConfig;
import tlc2.util.Vect;
import tlc2.value.impl.BoolValue;
import tlc2.value.impl.IntValue;
import tlc2.value.impl.StringValue;
import util.SimpleFilenameToStream;

import java.util.ArrayList;
import java.util.List;

/**
 * Read a batch of verification profiles with the same parser that runs them.
 * Keep the interchange deliberately small. A new TLC feature must be understood
 * by the checker before profiles using it can count as evidence.
 */
final class TlcProfiles {
	public static void main(String[] args) {
		for (int index = 0; index < Integer.parseInt(args[0]); index++) {
			String file = index + ".cfg";
			try {
				ModelConfig profile = new ModelConfig(file, new SimpleFilenameToStream());
				profile.parse();
				checkSupported(profile);
				System.out.println(String.join("\t", file, profile.getSpec(), Boolean.toString(profile.getCheckDeadlock()),
						constants(profile.getConstants()), names(profile.getInvariants()), names(profile.getProperties()),
						names(profile.getConstraints()), names(profile.getActionConstraints())));
			} catch (RuntimeException failure) {
				throw new IllegalArgumentException("Cannot interpret " + file, failure);
			}
		}
	}

	private static void checkSupported(ModelConfig profile) {
		if (!profile.getOverrides().isEmpty() || !profile.getModOverrides().isEmpty() || !profile.getModConstants().isEmpty()) {
			throw new IllegalArgumentException("Operator substitutions and module overrides are unsupported");
		}
		if (profile.getSpec().isEmpty() || !profile.getInit().isEmpty() || !profile.getNext().isEmpty()
				|| !profile.getView().isEmpty() || !profile.getSymmetry().isEmpty() || !profile.getAlias().isEmpty()
				|| !profile.getPeriodic().isEmpty() || !profile.getRLReward().isEmpty()
				|| profile.getPossible().size() != 0 || profile.getPostConditions().size() != 0) {
			throw new IllegalArgumentException("Unsupported TLC exploration settings");
		}
	}

	private static String constants(Vect<?> bindings) {
		List<String> values = new ArrayList<>();
		for (int i = 0; i < bindings.size(); i++) {
			Vect<?> binding = (Vect<?>) bindings.elementAt(i);
			if (binding.size() != 2) {
				throw new IllegalArgumentException("Expected a scalar assignment");
			}
			Object value = binding.elementAt(1);
			if (!(value instanceof StringValue || value instanceof BoolValue || value instanceof IntValue)) {
				throw new IllegalArgumentException("Unsupported TLC constant type " + value.getClass());
			}
			// TLC quotes strings, so "TRUE" stays distinct from a boolean.
			values.add(binding.elementAt(0) + "=" + value);
		}
		return String.join("\u001f", values);
	}

	private static String names(Vect<?> identifiers) {
		List<String> names = new ArrayList<>();
		for (int index = 0; index < identifiers.size(); index++) {
			names.add(identifiers.elementAt(index).toString());
		}
		return String.join(" ", names);
	}
}
