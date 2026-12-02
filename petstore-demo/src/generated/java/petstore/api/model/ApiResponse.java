package petstore.api.model;

@javax.annotation.processing.Generated(date = "2026-11-02T16:43:32.1174704", value = "io.github.potjerodekool.openapi.common.generate.model.ModelsGenerator")
public class ApiResponse{

    public ApiResponse() {
    }

    public ApiResponse(
        int code,java.lang.String type,java.lang.String message) {
        this.code = code; 
        this.type = type; 
        this.message = message; 
    }

    @com.fasterxml.jackson.annotation.JsonProperty(value = "code")

    private int code;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "type")

    private java.lang.String type;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "message")

    private java.lang.String message;
    public int getCode() {
        return this.code;
    }
    public java.lang.String getType() {
        return this.type;
    }
    public java.lang.String getMessage() {
        return this.message;
    }
    public void setCode(final int code) {
        this.code = code;
    }
    public void setType(final java.lang.String type) {
        this.type = type;
    }
    public void setMessage(final java.lang.String message) {
        this.message = message;
    }
    public
     ApiResponse code(final int code) {
        this.code = code;
        return  this;
    }
    public
     ApiResponse type(final java.lang.String type) {
        this.type = type;
        return  this;
    }
    public
     ApiResponse message(final java.lang.String message) {
        this.message = message;
        return  this;
    }
}