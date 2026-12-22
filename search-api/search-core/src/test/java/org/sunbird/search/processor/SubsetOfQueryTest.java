package org.sunbird.search.processor;

import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;

public class SubsetOfQueryTest {

    private final SearchProcessor processor = new SearchProcessor("unused");

    @Test
    public void buildsTermsSetOnTheGivenField() {
        String json = processor.getSubsetOfQuery("skill.raw", Arrays.asList("s1", "s2", "s3")).toString();
        Assert.assertTrue(json, json.contains("\"terms_set\""));
        Assert.assertTrue(json, json.contains("\"skill.raw\""));
        Assert.assertTrue(json, json.contains("\"s1\"") && json.contains("\"s2\"") && json.contains("\"s3\""));
    }

    @Test
    public void requiresEveryValueTheDocumentHolds() {
        String json = processor.getSubsetOfQuery("skill.raw", Arrays.asList("s1")).toString();
        Assert.assertTrue(json, json.contains("Math.max(1, doc[params.field].size())"));
        Assert.assertTrue(json, json.contains("\"field\" : \"skill.raw\""));
    }

    @Test
    public void lowercasesAndDeduplicatesTheValues() {
        String json = processor.getSubsetOfQuery("skill.raw", Arrays.asList("S1", "s1", "s2")).toString();
        Assert.assertFalse(json, json.contains("\"S1\""));
        Assert.assertEquals(json, json.indexOf("\"s1\""), json.lastIndexOf("\"s1\""));
        Assert.assertTrue(json, json.contains("\"s2\""));
    }

    @Test
    public void keepsNonStringValuesAsTheyAre() {
        String json = processor.getSubsetOfQuery("count.raw", Arrays.asList(1, 2)).toString();
        Assert.assertTrue(json, json.contains("1") && json.contains("2"));
    }

    @Test
    public void keepsTheFieldNameOutOfTheScriptSource() {
        String hostile = "skill.raw'].size()); return 0; //";
        String json = processor.getSubsetOfQuery(hostile, Arrays.asList("s1")).toString();
        Assert.assertTrue(json, json.contains("\"source\" : \"Math.max(1, doc[params.field].size())\""));
    }
}
