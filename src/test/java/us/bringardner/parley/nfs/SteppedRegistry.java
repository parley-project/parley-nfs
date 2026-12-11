package us.bringardner.parley.nfs;

import us.bringardner.parley.iam.ParleyPrincipal;
import us.bringardner.parley.iam.registry.BasicUserRegistry;

/**
 * An in-memory registry for tests that sets up its users one step at a time. The framework's registry changes only
 * through {@code apply} (its single-step methods are protected, for subclasses like this one), so the test's
 * subclass opens the few steps the tests use. Nothing here runs outside tests.
 */
final class SteppedRegistry extends BasicUserRegistry {

	SteppedRegistry(int firstNumber) {
		super(firstNumber);
	}

	@Override
	public ParleyPrincipal createUser(String name) {
		return super.createUser(name);
	}

	@Override
	public ParleyPrincipal createGroup(String name) {
		return super.createGroup(name);
	}

	@Override
	public ParleyPrincipal setAttribute(ParleyPrincipal principal, String name, String value) {
		return super.setAttribute(principal, name, value);
	}

	@Override
	public boolean addMember(ParleyPrincipal group, ParleyPrincipal member) {
		return super.addMember(group, member);
	}
}
