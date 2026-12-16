/*
 * Copyright © 2022 Cask Data, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package io.cdap.plugin.servicenow.source;

import io.cdap.cdap.api.data.format.StructuredRecord;
import io.cdap.cdap.api.data.format.UnexpectedFormatException;
import io.cdap.cdap.api.data.schema.Schema;
import io.cdap.cdap.api.macro.Macros;
import io.cdap.cdap.api.plugin.PluginProperties;
import io.cdap.plugin.servicenow.apiclient.ServiceNowTableAPIClientImpl;
import io.cdap.plugin.servicenow.apiclient.ServiceNowTableDataResponse;
import io.cdap.plugin.servicenow.connector.ServiceNowConnectorConfig;
import io.cdap.plugin.servicenow.connector.ServiceNowRecordConverter;
import io.cdap.plugin.servicenow.util.ServiceNowColumn;
import io.cdap.plugin.servicenow.util.ServiceNowConstants;
import io.cdap.plugin.servicenow.util.SourceQueryMode;
import io.cdap.plugin.servicenow.util.SourceValueType;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExpectedException;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.powermock.api.mockito.PowerMockito;
import org.powermock.core.classloader.annotations.PrepareForTest;
import org.powermock.modules.junit4.PowerMockRunner;

import java.io.IOException;
import java.math.BigDecimal;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RunWith(PowerMockRunner.class)
@PrepareForTest({ServiceNowTableAPIClientImpl.class, ServiceNowSourceConfig.class, ServiceNowRecordReader.class})
public class ServiceNowRecordReaderTest {

  private static final String CLIENT_ID = "client_id";
  private static final String CLIENT_SECRET = "client_secret";
  private static final String REST_API_ENDPOINT = "https://ven05127.service-now.com";
  private static final String USER = "user";
  private static final String PASSWORD = "password";

  @Rule
  public ExpectedException thrown = ExpectedException.none();
  private ServiceNowSourceConfig serviceNowSourceConfig;
  private ServiceNowRecordReader serviceNowRecordReader;

  @Before
  public void initializeTests() {
    serviceNowSourceConfig = ServiceNowSourceConfigHelper.newConfigBuilder()
      .setReferenceName("referenceName")
      .setRestApiEndpoint(REST_API_ENDPOINT)
      .setUser(USER)
      .setPassword(PASSWORD)
      .setClientId(CLIENT_ID)
      .setClientSecret(CLIENT_SECRET)
      .setTableName("sys_user")
      .setValueType("Actual")
      .setStartDate("2021-12-30")
      .setEndDate("2021-12-31")
      .setPageSize(10)
      .setLegacyMapping(true)
      .setTableNameField("tablename")
      .build();

    serviceNowRecordReader = new ServiceNowRecordReader(serviceNowSourceConfig);
  }

  @Test
  public void testConstructor() throws IOException {
    serviceNowRecordReader.close();
    Assert.assertEquals(0, serviceNowRecordReader.pos);
  }

  @Test
  public void testConstructor2() throws IOException {
    ServiceNowSourceConfig serviceNowSourceConfig = new ServiceNowSourceConfig("referenceName",
                                                                               "Query Mode",
                                                                               "Application Name",
                                                                               "tablename",
                                                                               "tablename",
                                                                               "42",
                                                                               "Client Secret",
                                                                               "https://ven05127." +
                                                                                 "service-now.com/", "User",
                                                                               "password",
                                                                               "Actual",
                                                                               "2021-12-30",
                                                                               "2021-12-31", 10,
                                                                               false);

    serviceNowRecordReader.close();
    Assert.assertEquals(0, serviceNowRecordReader.pos);
    Assert.assertEquals("tablename", serviceNowSourceConfig.getTableNameField());
    Assert.assertEquals("tablename", serviceNowSourceConfig.getTableName());
    Assert.assertEquals("2021-12-30", serviceNowSourceConfig.getStartDate());
    Assert.assertEquals("referenceName", serviceNowSourceConfig.getReferenceName());
    Assert.assertEquals("2021-12-31", serviceNowSourceConfig.getEndDate());
    PluginProperties properties = serviceNowSourceConfig.getProperties();
    Assert.assertEquals("PluginProperties{properties={}, macros=Macros{lookupProperties=[], " +
                          "macroFunctions=[]}}", properties.toString());
    Assert.assertTrue(properties.getProperties().isEmpty());
    Macros macros = properties.getMacros();
    Assert.assertEquals("Macros{lookupProperties=[], macroFunctions=[]}", macros.toString());
    Assert.assertTrue(macros.getMacroFunctions().isEmpty());
    Assert.assertTrue(macros.getLookups().isEmpty());
  }

  @Test
  public void testConvertToValue() {

    Schema fieldSchema = Schema.recordOf("record", Schema.Field.of("TimeField",
                                                                   Schema.of(Schema.LogicalType.TIMESTAMP_MILLIS)));
    StructuredRecord.Builder recordBuilder = StructuredRecord.builder(fieldSchema);
    Map<String, String> map = new HashMap<>();
    map.put("TimeField", "value");
    thrown.expect(IllegalStateException.class);
    ServiceNowRecordConverter.convertToValue("TimeField", fieldSchema, map, recordBuilder, false);
  }

  @Test
  public void testConvertToDateTimeValue() {
    Schema recordSchema = Schema.recordOf(
        "record",
        Schema.Field.of("DateTimeField", Schema.of(Schema.LogicalType.DATETIME))
    );
    Schema fieldSchema = recordSchema.getField("DateTimeField").getSchema();

    List<String> dateTimeValues = Arrays.asList(
        "2025-05-14 13:45:30",
        "2025-05-14 13:45",
        "14-04-2025 13.45.32",
        "14-04-25 13.45.34",
        "14/05/2025 13:45:30",
        "14.05.2025 01.45.30 PM",
        "14.05.2025 01:45:30 PM",
        "28/10/2017 01:00:01"
    );

    for (String value : dateTimeValues) {
      Map<String, String> inputMap = new HashMap<>();
      inputMap.put("DateTimeField", value);

      StructuredRecord.Builder recordBuilder = StructuredRecord.builder(recordSchema);
      try {
        ServiceNowRecordConverter.convertToValue("DateTimeField", fieldSchema, inputMap, recordBuilder, false);
        StructuredRecord record = recordBuilder.build();
        Assert.assertNotNull("Parsed datetime should not be null for input: " + value,
            record.get("DateTimeField"));
      } catch (UnexpectedFormatException e) {
        Assert.fail("Failed to parse valid datetime format: " + value + " - " + e.getMessage());
      }
    }
  }

  @Test
  public void testConvertToDateValue() {
    Schema recordSchema = Schema.recordOf(
        "record",
        Schema.Field.of("DateField", Schema.of(Schema.LogicalType.DATE))
    );
    Schema fieldSchema = recordSchema.getField("DateField").getSchema();

    List<String> dateValues = Arrays.asList(
        "2025-05-14",
        "14/05/2025",
        "14.05.2025",
        "02/10/2017"
    );

    for (String value : dateValues) {
      Map<String, String> inputMap = new HashMap<>();
      inputMap.put("DateField", value);

      StructuredRecord.Builder recordBuilder = StructuredRecord.builder(recordSchema);
      try {
        ServiceNowRecordConverter.convertToValue("DateField", fieldSchema, inputMap, recordBuilder, false);
        StructuredRecord record = recordBuilder.build();
        Assert.assertNotNull("Parsed date should not be null for input: " + value,
            record.get("DateField"));
      } catch (UnexpectedFormatException e) {
        Assert.fail("Failed to parse valid date format: " + value + " - " + e.getMessage());
      }
    }
  }

  @Test
  public void testConvertToTimeValue() {
    Schema recordSchema = Schema.recordOf(
        "record",
        Schema.Field.of("TimeField", Schema.of(Schema.LogicalType.TIME_MICROS))
    );
    Schema fieldSchema = recordSchema.getField("TimeField").getSchema();

    List<String> timeValues = Arrays.asList(
        "13:45:30",
        "13:45"
    );

    for (String value : timeValues) {
      Map<String, String> inputMap = new HashMap<>();
      inputMap.put("TimeField", value);

      StructuredRecord.Builder recordBuilder = StructuredRecord.builder(recordSchema);
      try {
        ServiceNowRecordConverter.convertToValue("TimeField", fieldSchema, inputMap, recordBuilder, false);
        StructuredRecord record = recordBuilder.build();
        Assert.assertNotNull("Parsed date should not be null for input: " + value,
            record.get("TimeField"));
      } catch (UnexpectedFormatException e) {
        Assert.fail("Failed to parse valid date format: " + value + " - " + e.getMessage());
      }
    }
  }

  @Test
  public void testConvertToValue_WithArrayFieldType_ParseAsString() {
    Schema recordSchema = Schema.recordOf(
      "record",
      Schema.Field.of("ArrayField", Schema.arrayOf(Schema.of(Schema.Type.STRING))
    ));
    Schema fieldSchema = recordSchema.getField("ArrayField").getSchema();
    Map<String, String> inputMap = new HashMap<>();
    inputMap.put("ArrayField", "\"service_sys_id_1_1\",\"service_sys_id_2_1\"");
    StructuredRecord.Builder recordBuilder = StructuredRecord.builder(recordSchema);
    ServiceNowRecordConverter.convertToValue("ArrayField", fieldSchema, inputMap, recordBuilder, true);
    StructuredRecord record = recordBuilder.build();
    Assert.assertEquals(inputMap.get("ArrayField"), record.get("ArrayField"));
  }

  @Test
  public void testConvertToValue_WithArrayFieldType_ParseAsArray() {
    Schema recordSchema = Schema.recordOf(
      "record",
      Schema.Field.of("ArrayField", Schema.arrayOf(Schema.of(Schema.Type.STRING))
      ));
    Schema fieldSchema = recordSchema.getField("ArrayField").getSchema();
    Map<String, String> inputMap = new HashMap<>();
    inputMap.put("ArrayField", "\"service_sys_id_1_1\",\"service_sys_id_2_1\"");
    StructuredRecord.Builder recordBuilder = StructuredRecord.builder(recordSchema);
    ServiceNowRecordConverter.convertToValue("ArrayField", fieldSchema, inputMap, recordBuilder, false);
    StructuredRecord record = recordBuilder.build();
    Assert.assertEquals(Arrays.asList(inputMap.get("ArrayField").split(",")), record.get("ArrayField"));
  }

  private Schema createDecimalRecordSchema() {
    return Schema.recordOf(
      "record",
      Schema.Field.of("DecimalField", Schema.nullableOf(
        Schema.decimalOf(ServiceNowConstants.SOURCE_DECIMAL_PRECISION, ServiceNowConstants.SOURCE_DECIMAL_SCALE)))
    );
  }

  private StructuredRecord convertDecimalRecord(Schema recordSchema, String value) {
    Schema fieldSchema = recordSchema.getField("DecimalField").getSchema();
    Map<String, String> inputMap = new HashMap<>();
    inputMap.put("DecimalField", value);
    StructuredRecord.Builder recordBuilder = StructuredRecord.builder(recordSchema);
    ServiceNowRecordConverter.convertToValue("DecimalField", fieldSchema, inputMap, recordBuilder, false);
    return recordBuilder.build();
  }

  @Test
  public void convertToValue_validDecimalStrings_returnsExactBigDecimal() {
    Schema recordSchema = createDecimalRecordSchema();
    Map<String, String> testCases = new HashMap<>();
    testCases.put("200.47", "200.470000000");
    testCases.put("123456789123456789.123456789", "123456789123456789.123456789");
    testCases.put("1.0E18", "1000000000000000000.000000000");
    testCases.put("1.2345678912345678E17", "123456789123456780.000000000");
    testCases.put("-0.000000001", "-0.000000001");
    testCases.put("0", "0.000000000");
    testCases.put("1,234,567.89", "1234567.890000000");
    testCases.put("-1,234,567.89", "-1234567.890000000");
    testCases.put("  42.5  ", "42.500000000");
    testCases.put("1.1234567895", "1.123456790");

    for (Map.Entry<String, String> entry : testCases.entrySet()) {
      StructuredRecord record = convertDecimalRecord(recordSchema, entry.getKey());

      Assert.assertEquals("Exact BigDecimal mismatch for input: " + entry.getKey(),
        new BigDecimal(entry.getValue()), record.getDecimal("DecimalField"));
    }
  }

  @Test
  public void convertToValue_nullAndEmptyDecimalStrings_returnsNull() {
    Schema recordSchema = createDecimalRecordSchema();
    List<String> values = Arrays.asList(null, "");

    for (String value : values) {
      StructuredRecord record = convertDecimalRecord(recordSchema, value);

      Assert.assertNull(record.getDecimal("DecimalField"));
    }
  }

  @Test
  public void convertToValue_decimalPrecisionOverflow_throwsUnexpectedFormatException() {
    Schema recordSchema = createDecimalRecordSchema();
    // 30 integer digits + 9 fractional digits = 39 > 38 precision
    String overflowValue = "123456789012345678901234567890.0";
    thrown.expect(UnexpectedFormatException.class);

    convertDecimalRecord(recordSchema, overflowValue);
  }

  @Test
  public void convertToDecimalValue_invalidDecimalStrings_throwsUnexpectedFormatException() {
    List<String> invalidValues = Arrays.asList("not_a_number", "123abc", "NaN", "12.34.56", "   ");
    String testFieldName = "u_price";

    for (String badValue : invalidValues) {
      UnexpectedFormatException thrownException = null;

      try {
        ServiceNowRecordConverter.convertToDecimalValue(
          badValue, testFieldName, ServiceNowConstants.SOURCE_DECIMAL_SCALE);
      } catch (UnexpectedFormatException exception) {
        thrownException = exception;
      }

      Assert.assertNotNull("Expected UnexpectedFormatException for input: " + badValue, thrownException);
      String expectedMessage = String.format("Field '%s' with value '%s' is not in valid format.",
        testFieldName, badValue);
      Assert.assertEquals(expectedMessage, thrownException.getMessage());
    }
  }

  @Test
  public void testConvertToDoubleValue() throws ParseException {
    Assert.assertEquals(42.0, ServiceNowRecordConverter.convertToDoubleValue("42", "code"),
                        0.0);
  }

  @Test
  public void testConvertToDoubleValue_ThrowsExceptionForBadData() {
    String badValue = "not_a_number";
    String testFieldName = "code";

    try {
      // 1. Attempt the conversion with bad data
      ServiceNowRecordConverter.convertToDoubleValue(badValue, testFieldName);

      // 2. If the line above DOES NOT throw an error, fail the test immediately
      Assert.fail("Expected an UnexpectedFormatException to be thrown, but it was not.");

    } catch (UnexpectedFormatException exception) {
      // 3. Catch the exception and assert the message matches perfectly
      String expectedMessage = "Field 'code' with value 'not_a_number' is not in valid format.";
      Assert.assertEquals(expectedMessage, exception.getMessage());
    }
  }

  @Test
  public void testConvertToIntegerValue() throws ParseException {
    Assert.assertEquals(42, ServiceNowRecordConverter.convertToIntegerValue("42", "code").intValue());
  }

  @Test
  public void testConvertToIntegerValue_ThrowsExceptionForBadData() {
    String badValue = "not_an_integer";
    String testFieldName = "code";

    try {
      // Attempt the conversion with bad data
      ServiceNowRecordConverter.convertToDoubleValue(badValue, testFieldName);

      // If the line above DOES NOT throw an error, fail the test immediately
      Assert.fail("Expected an UnexpectedFormatException to be thrown, but it was not.");

    } catch (UnexpectedFormatException exception) {
      // Catch the exception and assert the message matches perfectly
      String expectedMessage = "Field 'code' with value 'not_an_integer' is not in valid format.";
      Assert.assertEquals(expectedMessage, exception.getMessage());
    }
  }

  @Test
  public void testConvertToBooleanValue() {
    Assert.assertTrue(ServiceNowRecordConverter.convertToBooleanValue("true", "accept"));
  }

  @Test(expected = UnexpectedFormatException.class)
  public void testConvertToBooleanValueForInvalidFieldValue() {
    Assert.assertTrue(ServiceNowRecordConverter.convertToBooleanValue("1", "accept"));
  }

  @Test
  public void testConvertToBooleanValue_ThrowsExceptionForBadData() {
    String badValue = "not_a_boolean";
    String testFieldName = "accept";

    try {
      // Attempt the conversion with bad data
      ServiceNowRecordConverter.convertToDoubleValue(badValue, testFieldName);

      // If the line above DOES NOT throw an error, fail the test immediately
      Assert.fail("Expected an UnexpectedFormatException to be thrown, but it was not.");

    } catch (UnexpectedFormatException exception) {
      // Catch the exception and assert the message matches perfectly
      String expectedMessage = "Field 'accept' with value 'not_a_boolean' is not in valid format.";
      Assert.assertEquals(expectedMessage, exception.getMessage());
    }
  }

  @Test
  public void testFetchData() throws Exception {
    String tableName = serviceNowSourceConfig.getTableName();
    SourceValueType valueType = serviceNowSourceConfig.getValueType();
    ServiceNowTableAPIClientImpl restApi = Mockito.mock(ServiceNowTableAPIClientImpl.class);
    ServiceNowInputSplit split = new ServiceNowInputSplit(tableName, 1, null);
    ServiceNowRecordReader serviceNowRecordReader = new ServiceNowRecordReader(serviceNowSourceConfig);
    List<Map<String, String>> results = new ArrayList<>();
    Map<String, String> map = new HashMap<>();
    map.put("calendar_integration", "1");
    map.put("country", "India");
    map.put("sys_updated_on", "2019-04-05 21:54:45");
    map.put("web_service_access_only", "false");
    map.put("notification", "2");
    map.put("enable_multifactor_authn", "false");
    map.put("sys_updated_by", "system");
    map.put("sys_created_on", "2019-04-05 21:09:12");
    results.add(map);
    ServiceNowTableDataResponse response = new ServiceNowTableDataResponse();
    ServiceNowColumn column1 = new ServiceNowColumn("calendar_integration", "integer");
    ServiceNowColumn column2 = new ServiceNowColumn("vip", "boolean");
    List<ServiceNowColumn> columns = new ArrayList<>();
    columns.add(column1);
    columns.add(column2);
    response.setColumns(columns);
    response.setResult(results);
    response.setTotalRecordCount(1);
    PowerMockito.whenNew(ServiceNowTableAPIClientImpl.class).withAnyArguments().thenReturn(restApi);
    Mockito.when(restApi.fetchTableRecordsRetryableMode(tableName, serviceNowSourceConfig.getValueType(),
            split.getFilterQuery(), split.getOffset(),
                                                        serviceNowSourceConfig.getPageSize())).thenReturn(results);
    Mockito.when(restApi.fetchTableSchema(tableName, valueType))
      .thenReturn(Schema.recordOf(Schema.Field.of("calendar_integration", Schema.of(Schema.Type.STRING))));
    serviceNowRecordReader.initialize(split);
    Assert.assertTrue(serviceNowRecordReader.nextKeyValue());
  }

  @Test
  public void testFetchDataReportingMode() throws Exception {
    serviceNowSourceConfig = ServiceNowSourceConfigHelper.newConfigBuilder()
      .setReferenceName("referenceName")
      .setRestApiEndpoint(REST_API_ENDPOINT)
      .setUser(USER)
      .setPassword(PASSWORD)
      .setClientId(CLIENT_ID)
      .setClientSecret(CLIENT_SECRET)
      .setQueryMode(SourceQueryMode.REPORTING.getValue())
      .setApplicationName("Procurement")
      .setValueType("Actual")
      .setStartDate("2021-12-30")
      .setEndDate("2021-12-31")
      .setTableNameField("tablename")
      .build();

    serviceNowRecordReader = new ServiceNowRecordReader(serviceNowSourceConfig);
    String tableName = serviceNowSourceConfig.getTableName();
    ServiceNowTableAPIClientImpl restApi = Mockito.mock(ServiceNowTableAPIClientImpl.class);
    ServiceNowInputSplit split = new ServiceNowInputSplit(tableName, 1, null);
    ServiceNowRecordReader serviceNowRecordReader = new ServiceNowRecordReader(serviceNowSourceConfig);
    List<Map<String, String>> results = new ArrayList<>();
    Map<String, String> map = new HashMap<>();
    map.put("calendar_integration", "1");
    map.put("country", "India");
    map.put("sys_updated_on", "2019-04-05 21:54:45");
    map.put("web_service_access_only", "false");
    map.put("notification", "2");
    map.put("enable_multifactor_authn", "false");
    map.put("sys_updated_by", "system");
    map.put("sys_created_on", "2019-04-05 21:09:12");
    results.add(map);
    ServiceNowTableDataResponse response = new ServiceNowTableDataResponse();
    ServiceNowColumn column1 = new ServiceNowColumn("calendar_integration", "integer");
    ServiceNowColumn column2 = new ServiceNowColumn("vip", "boolean");
    List<ServiceNowColumn> columns = new ArrayList<>();
    columns.add(column1);
    columns.add(column2);
    response.setColumns(columns);
    response.setResult(results);
    response.setTotalRecordCount(1);
    PowerMockito.whenNew(ServiceNowTableAPIClientImpl.class).withAnyArguments().thenReturn(restApi);
    Mockito.when(restApi.fetchTableRecordsRetryableMode(tableName, serviceNowSourceConfig.getValueType(),
                                                        split.getFilterQuery(), split.getOffset(),
                                                        serviceNowSourceConfig.getPageSize())).thenReturn(results);
    Mockito.when(restApi.fetchTableSchema(tableName, serviceNowSourceConfig.getValueType()))
      .thenReturn(Schema.recordOf(Schema.Field.of("calendar_integration", Schema.of(Schema.Type.STRING))));
    serviceNowRecordReader.initialize(split);
    Assert.assertTrue(serviceNowRecordReader.nextKeyValue());
  }

  @Test
  public void testFetchDataOnInvalidTable() throws Exception {
    serviceNowSourceConfig = ServiceNowSourceConfigHelper.newConfigBuilder()
      .setReferenceName("referenceName")
      .setRestApiEndpoint(REST_API_ENDPOINT)
      .setUser(USER)
      .setPassword(PASSWORD)
      .setClientId(CLIENT_ID)
      .setClientSecret(CLIENT_SECRET)
      .setTableName("")
      .setValueType("Actual")
      .setStartDate("2021-01-01")
      .setEndDate("2022-02-18")
      .setTableNameField("tablename")
      .build();

    String tableName = serviceNowSourceConfig.getTableName();
    ServiceNowTableAPIClientImpl restApi = Mockito.mock(ServiceNowTableAPIClientImpl.class);
    ServiceNowInputSplit split = new ServiceNowInputSplit(tableName, 1, null);
    ServiceNowRecordReader serviceNowRecordReader = new ServiceNowRecordReader(serviceNowSourceConfig);
    List<Map<String, String>> results = new ArrayList<>();
    PowerMockito.whenNew(ServiceNowTableAPIClientImpl.class).withAnyArguments().thenReturn(restApi);
    Mockito.when(restApi.fetchTableRecords(tableName, serviceNowSourceConfig.getValueType(),
                                           split.getFilterQuery(),
                                           split.getOffset(),
                                           serviceNowSourceConfig.getPageSize())).thenReturn(results);
    ServiceNowTableDataResponse response = new ServiceNowTableDataResponse();
    response.setResult(results);
    Mockito.when(restApi.fetchTableSchema(tableName, serviceNowSourceConfig.getValueType()))
      .thenReturn(Schema.recordOf(Schema.Field.of("calendar_integration", Schema.of(Schema.Type.STRING))));
    serviceNowRecordReader.initialize(split);
    Assert.assertFalse(serviceNowRecordReader.nextKeyValue());
  }
}
