package com.openminis.app.assistant.execution

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MorningBriefWeatherDataTest {

    @Test
    fun `amap lives map to weather data block`() {
        val json = JSONObject(
            """{"status":"1","lives":[{"city":"张掖市","weather":"多云","temperature":"-13","humidity":"57","winddirection":"东南","windpower":"2"}]}""",
        )
        val out = WeatherFastAnswer.weatherDataFromAmap(json)!!
        val data = out.getJSONObject("data")
        assertEquals("张掖市", data.getString("city"))
        assertEquals("多云", data.getString("type"))
        assertEquals("-13", data.getString("temp"))
        assertEquals("57%", data.getString("humidity"))
        assertEquals("东南风2级", data.getString("wind"))
        assertEquals("amap", out.getString("source"))
    }

    @Test
    fun `open-meteo current and daily map to weather data block`() {
        val json = JSONObject(
            """{"current":{"temperature_2m":-5.2,"relative_humidity_2m":60,"weather_code":2},
               "daily":{"temperature_2m_max":[1.0],"temperature_2m_min":[-8.0]}}""",
        )
        val out = WeatherFastAnswer.weatherDataFromOpenMeteo(json)!!
        val data = out.getJSONObject("data")
        assertEquals("-5.2", data.getString("temp"))
        assertEquals("60%", data.getString("humidity"))
        assertEquals("多云", data.getString("type"))
        assertEquals("高温 1℃", data.getString("high"))
        assertEquals("低温 -8℃", data.getString("low"))
        assertEquals("open-meteo", out.getString("source"))
    }

    @Test
    fun `missing fields return null instead of throwing`() {
        assertNull(WeatherFastAnswer.weatherDataFromAmap(JSONObject("""{"status":"0"}""")))
        assertNull(WeatherFastAnswer.weatherDataFromOpenMeteo(JSONObject("{}")))
    }
}
