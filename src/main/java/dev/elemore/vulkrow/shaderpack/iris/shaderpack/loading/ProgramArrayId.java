// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/shaderpack/loading/ProgramArrayId.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.shaderpack.loading; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.shaderpack.loading;

public enum ProgramArrayId {
	Setup(ProgramGroup.Setup, 100),
	Begin(ProgramGroup.Begin, 100),
	ShadowComposite(ProgramGroup.ShadowComposite, 100),
	Prepare(ProgramGroup.Prepare, 100),
	Deferred(ProgramGroup.Deferred, 100),
	Composite(ProgramGroup.Composite, 100),
	;

	private final ProgramGroup group;
	private final int numPrograms;

	ProgramArrayId(ProgramGroup group, int numPrograms) {
		this.group = group;
		this.numPrograms = numPrograms;
	}

	public ProgramGroup getGroup() {
		return group;
	}

	public String getSourcePrefix() {
		return group.getBaseName();
	}

	public int getNumPrograms() {
		return numPrograms;
	}
}
