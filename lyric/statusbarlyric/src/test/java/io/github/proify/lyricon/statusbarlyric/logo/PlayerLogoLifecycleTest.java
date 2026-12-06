package io.github.proify.lyricon.statusbarlyric.logo;

import io.github.proify.lyricon.subscriber.ProviderLogo;
import org.junit.Test;
import java.lang.reflect.Field;
import static org.mockito.Mockito.*;
import static org.mockito.Answers.CALLS_REAL_METHODS;

public class PlayerLogoLifecycleTest {
    private LyricLogoView viewWith(AppLogoStrategy strategy) throws Exception {
        LyricLogoView view = mock(LyricLogoView.class, CALLS_REAL_METHODS);
        Field field = LyricLogoView.class.getDeclaredField("strategy");
        field.setAccessible(true);
        field.set(view, strategy);
        return view;
    }
    @Test public void switchRefreshesIconEvenWhenBothProviderLogosAreNull() throws Exception {
        AppLogoStrategy strategy = mock(AppLogoStrategy.class);
        LyricLogoView view = viewWith(strategy);
        view.setActivePackage("com.netease.cloudmusic");
        view.setActivePackage("com.tencent.qqmusic");
        verify(strategy, times(2)).updateContent();
    }
    @Test public void duplicatePackageDoesNotReloadIcon() throws Exception {
        AppLogoStrategy strategy = mock(AppLogoStrategy.class);
        LyricLogoView view = viewWith(strategy);
        view.setActivePackage("com.tencent.qqmusic");
        view.setActivePackage("com.tencent.qqmusic");
        verify(strategy).updateContent();
    }
    @Test public void appStrategyRechecksOnAttach() {
        LyricLogoView view = mock(LyricLogoView.class);
        when(view.getDrawable()).thenReturn(mock(android.graphics.drawable.Drawable.class));
        AppLogoStrategy strategy = spy(new AppLogoStrategy(view));
        doNothing().when(strategy).updateContent();
        strategy.onAttach();
        verify(strategy).updateContent();
    }
    @Test public void providerStrategyRetriesAfterPreviouslyFailedLoad() {
        LyricLogoView view = mock(LyricLogoView.class);
        when(view.getProviderLogo()).thenReturn(mock(ProviderLogo.class));
        ProviderLogoStrategy strategy = spy(new ProviderLogoStrategy(view));
        doNothing().when(strategy).updateContent();
        strategy.onAttach();
        verify(strategy).updateContent();
    }
}
