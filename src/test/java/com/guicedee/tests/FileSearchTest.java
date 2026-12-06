package com.guicedee.tests;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.config.IPathContentsRejectListScanner;
import com.guicedee.guicedinjection.GuiceContext;
import io.github.classgraph.ResourceList;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

public class FileSearchTest {

    @Test
    public void findJSFiles() {
        //    LogFactory.configureConsoleColourOutput(Level.FINE);
        GuiceContext.instance()
                .getConfig()
                .setPathScanning(true)
                .setExcludePackages(true)
                .setExcludeParentModules(true);

        GuiceContext.instance().loadPathRejectScanners().add(new TestPathRejectScanner());

        IGuiceContext.registerModule(FileSearchTest.class);
        IGuiceContext.getContext().inject();

        ResourceList resourceswithPattern = GuiceContext.instance()
                .getScanResult()
                .getResourcesMatchingPattern(Pattern.compile("(.*)\\/resources\\/testResourceFind\\.js"));
        System.out.println("Resource List found : " + resourceswithPattern);

        ResourceList resourceswithPatternTest2 = GuiceContext.instance()
                .getScanResult()
                .getResourcesMatchingPattern(Pattern.compile("(META-INF)?\\/?resources\\/testResourceFind\\.js"));
        System.out.println("Resource List found : " + resourceswithPatternTest2);

        ResourceList resourcesWithLeafName =
                GuiceContext.instance().getScanResult().getResourcesWithLeafName("resources/testResourceFind.js");
        System.out.println("Resource List found : " + resourcesWithLeafName);

        ResourceList resourcesWithLeafName2 =
                GuiceContext.instance().getScanResult().getResourcesWithLeafName("testResourceFind.js");
        System.out.println("Resource List found : " + resourcesWithLeafName2);
    }

    static class TestPathRejectScanner implements IPathContentsRejectListScanner<TestPathRejectScanner> {
        @Override
        public Set<String> searchFor() {
            Set<String> output = new HashSet<>();
            output.add("/META-INF/services/maven");
            return output;
        }
    }
}
