/********************************************************************\
 * This program is free software; you can redistribute it and/or    *
 * modify it under the terms of the GNU General Public License as   *
 * published by the Free Software Foundation; either version 2 of   *
 * the License, or (at your option) any later version.              *
 *                                                                  *
 * This program is distributed in the hope that it will be useful,  *
 * but WITHOUT ANY WARRANTY; without even the implied warranty of   *
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the    *
 * GNU General Public License for more details.                     *
 *                                                                  *
 * You should have received a copy of the GNU General Public License*
 * along with this program; if not, contact:                        *
 *                                                                  *
 * Free Software Foundation           Voice:  +1-617-542-5942       *
 * 51 Franklin Street, Fifth Floor    Fax:    +1-617-542-2652       *
 * Boston, MA  02110-1301,  USA       gnu@gnu.org                   *
 *                                                                  *
\********************************************************************/
package net.raohome.gnucash.sample;

import java.io.InputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectReader;

import net.raohome.gnucash.objects.JSONUtils;

public class TwelveDataPriceProvider implements PriceProvider {


	static class PriceInformation {
		private BigDecimal price;
		private Integer code;
		private String message, status;

		public Integer getCode() {
			return code;
		}

		public void setCode(Integer code) {
			this.code = code;
		}

		public String getMessage() {
			return message;
		}

		public void setMessage(String message) {
			this.message = message;
		}

		public String getStatus() {
			return status;
		}

		public void setStatus(String status) {
			this.status = status;
		}

		public BigDecimal getPrice() {
			return price;
		}

		public void setPrice(BigDecimal price) {
			this.price = price;
		}
	}

	@Override
	public BigDecimal latestPrice(String symbol) {
		String key = System.getProperty("TWELVE_MONKEY_API_KEY");
		if (key == null) {
			key = System.getenv("TWELVE_MONKEY_API_KEY");
		}
		if (key == null) {
			throw new NullPointerException("No property defined for \"TWELVE_MONKEY_API_KEY\"");
		}
		String sUrl = String.format("https://api.twelvedata.com/price?symbol=%s&apikey=%s", symbol, key);

		PriceInformation info = makeCall(sUrl,symbol, 0);
		if (info != null) {
			return info.price;
		}
		return null;
	}

	
	

	PriceInformation makeCall(String sUrl, String symbol, int count) {
	    if (count == 3) {
	        System.err.println("Too many attempts. Aborting call for " + sUrl);
	        return null;
	    }
	    
	    HttpURLConnection connection = null;
	    try {
	        URI url = URI.create(sUrl);
	        connection = (HttpURLConnection) url.toURL().openConnection();
	        connection.setRequestMethod("GET");

	        // Read the HTTP response code directly from the header
	        int responseCode = connection.getResponseCode();

	        // Handle HTTP 429 Rate Limit directly from headers
	        if (responseCode == 429) {
	            System.out.println("Encountered 429 rate limit via HTTP Header. Waiting...");
	            Thread.sleep(Duration.ofSeconds(90).toMillis());
	            return makeCall(sUrl, symbol, count + 1);
	        }

	        // Determine which stream to read (normal vs error)
	        InputStream is = (responseCode >= 200 && responseCode < 300) 
	            ? connection.getInputStream() 
	            : connection.getErrorStream();

	        if (is == null) {
	            System.err.println("No response body received for " + symbol);
	            return null;
	        }

	        try (InputStream autoCloseIs = is) {
	            ObjectReader reader = JSONUtils.getMapper().readerFor(PriceInformation.class);
	            PriceInformation info = reader.readValue(autoCloseIs);
	            
	            // Check for API-level payload errors (if code is inside JSON response)
	            if (info != null && info.code != null) {
	                if (429 == info.code) {
	                    System.out.println("Encountered 429 rate limit via JSON payload. Waiting...");
	                    Thread.sleep(Duration.ofSeconds(90).toMillis());
	                    return makeCall(sUrl, symbol, count + 1);
	                } else {
	                    System.out.printf("Error, cannot find price for %s, message %s, code %d%n", symbol, info.message, info.code);
	                    return null;
	                }
	            }
	            return info;
	        }
	    } catch (Exception e) {
	        throw new RuntimeException(e);
	    } finally {
	        if (connection != null) {
	            connection.disconnect();
	        }
	    }
	}


	public static void main(String[] args) throws Exception {
		if (args.length != 1) {
			System.err.println("TwelveDataPriceProvider <symbols file>\nOne symbol per line");
			System.exit(1);
		}
		for (String symbol : Files.readAllLines(Paths.get(args[0]))) {

			System.out.printf("%s:%s%n", symbol, new TwelveDataPriceProvider().latestPrice(symbol));
		}

	}

}
