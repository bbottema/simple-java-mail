package org.simplejavamail.util;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.mailer.config.Pkcs12Config;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;

import static demo.ResourceFolderHelper.determineResourceFolder;

public class TestDataHelper {

	private static final String RESOURCES_PKCS = determineResourceFolder("simple-java-mail") + "/test/resources/pkcs12";

	@NotNull
	public static Pkcs12Config loadPkcs12KeyStore() {
		return Pkcs12Config.builder()
				.pkcs12Store(RESOURCES_PKCS + "/smime_keystore.pkcs12")
				.storePassword("letmein")
				.keyAlias("smime_test_user_alias_rsa")
				.keyPassword("letmein")
				.build();
	}

	public static int getUrl(String urlStr) {
		try {
			return ((HttpURLConnection) new URL(urlStr).openConnection()).getResponseCode();
		} catch (IOException e) {
			return HttpURLConnection.HTTP_NOT_FOUND;
		}
	}
}
