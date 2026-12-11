package com.liskovsoft.sharedutils.locale;

import com.liskovsoft.sharedutils.prefs.GlobalPreferences;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.util.Locale;

import static org.junit.Assert.assertEquals;

@RunWith(RobolectricTestRunner.class)
public class LocaleUpdaterTest {
    private String mSavedLanguage;
    private String mSavedCountry;

    @Before
    public void setUp() {
        mSavedLanguage = getPrefs().getPreferredLanguage();
        mSavedCountry = getPrefs().getPreferredCountry();
    }

    @After
    public void tearDown() {
        getPrefs().setPreferredLanguage(mSavedLanguage);
        getPrefs().setPreferredCountry(mSavedCountry);
        LocaleUpdater.clearCache();
    }

    /**
     * Simplified Chinese (zh_CN in the language list) with another country, e.g. a user in the US: zh_US is Traditional on Android 7+,
     * which matches resources by script, and the app showed the zh-rTW strings
     */
    @Test
    public void simplifiedChineseStaysSimplifiedWithAnotherCountry() {
        assertEquals(new Locale("zh", "CN"), savedLocale("zh_CN", "US"));
    }

    @Test
    public void aLanguageWithoutACountryOfItsOwnTakesTheOneChosen() {
        assertEquals(new Locale("ru", "US"), savedLocale("ru", "US"));
    }

    private static Locale savedLocale(String language, String country) {
        getPrefs().setPreferredLanguage(language);
        getPrefs().setPreferredCountry(country);
        LocaleUpdater.clearCache();

        return LocaleUpdater.getSavedLocale(RuntimeEnvironment.getApplication());
    }

    private static GlobalPreferences getPrefs() {
        return GlobalPreferences.instance(RuntimeEnvironment.getApplication());
    }
}
