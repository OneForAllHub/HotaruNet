use hotaru_core::ipc::{send_pipe_request, IpcRequest, IpcResponse, SERVICE_PIPE_NAME};
#[tokio::main]
async fn main() {
    match send_pipe_request(SERVICE_PIPE_NAME, &IpcRequest::Ping { token: String::new() }).await {
        Ok(IpcResponse::Ok { snapshot }) => println!("installed service protocol={} state={} running={}", snapshot.service_protocol, snapshot.state, snapshot.is_running),
        Ok(IpcResponse::Err { message }) => println!("installed service Err: {message}"),
        Err(e) => println!("installed service unavailable: {e}"),
    }
}
