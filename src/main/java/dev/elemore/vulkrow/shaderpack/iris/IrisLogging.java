// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/IrisLogging.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class IrisLogging {
	public static final boolean ENABLE_SPAM = false; // IrisPlatformHelpers.getInstance().isDevelopmentEnvironment();

	private final Logger logger;

	public IrisLogging(String loggerName) {
		this.logger = LoggerFactory.getLogger(loggerName);
	}

	public void fatal(String fatal) {
		this.logger.error(LogUtils.FATAL_MARKER, fatal);
	}

	public void fatal(String fatal, Throwable t) {
		this.logger.error(LogUtils.FATAL_MARKER, fatal, t);
	}

	public void error(String error) {
		this.logger.error(error);
	}

	public void error(String error, Object... o) {
		this.logger.error(error, o);
	}

	public void error(String error, Throwable t) {
		this.logger.error(error, t);
	}

	public void warn(String warning) {
		this.logger.warn(warning);
	}

	public void warn(String warning, Object... object) {
		this.logger.warn(warning, object);
	}

	public void warn(String warning, Throwable t) {
		this.logger.warn(warning, t);
	}

	public void warn(Throwable o) {
		this.logger.warn("", o);
	}

	public void info(String info) {
		this.logger.info(info);
	}

	public void info(String info, Object... o) {
		this.logger.info(info, o);
	}

	public void debug(String debug) {
		this.logger.debug(debug);
	}

	public void debug(String debug, Throwable t) {
		this.logger.debug(debug, t);
	}
}
