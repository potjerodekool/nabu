package petstore.api.config;

import org.springframework.context.annotation.Configuration;
import javax.annotation.processing.Generated;
import org.springframework.context.annotation.Bean;
import io.swagger.v3.oas.models.OpenAPI;
import java.util.List;

@Configuration()
@Generated(value = "io.github.potjerodekool.openapi.spring.web.generate.config.SpringOpenApiConfigGenerator")

class OpenApiConfiguration {

	@Bean()public OpenAPI api() {
		return new io.swagger.v3.oas.models.OpenAPI().servers(List.of(new io.swagger.v3.oas.models.servers.Server().url("https://petstore.swagger.io/v2"), new io.swagger.v3.oas.models.servers.Server().url("http://petstore.swagger.io/v2"))).info(new io.swagger.v3.oas.models.info.Info().title("Swagger Petstore").description("This is a sample server Petstore server.  You can find out more about Swagger at [http://swagger.io](http://swagger.io) or on [irc.freenode.net, #swagger](http://swagger.io/irc/).  For this sample, you can use the api key `special-key` to test the authorization filters.").termsOfService("http://swagger.io/terms/").version("1.0.8").license(new io.swagger.v3.oas.models.info.License().name("Apache 2.0").url("http://www.apache.org/licenses/LICENSE-2.0.html")).contact(new io.swagger.v3.oas.models.info.Contact().email("apiteam@swagger.io")));
	}

}