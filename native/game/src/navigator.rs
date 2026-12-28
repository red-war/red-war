//! Downloads what the game asks for, by way of the program, which has the browser's cookies and a cache.

use crate::Message;
use crate::host::{Fetched, Host};
use crate::sockets;
use async_channel::{Receiver, Sender};
use ruffle_core::backend::navigator::{
    ErrorResponse, NavigationMethod, NavigatorBackend, OwnedFuture, Request, SuccessResponse, async_return,
    create_fetch_error, get_encoding,
};
use ruffle_core::indexmap::IndexMap;
use ruffle_core::loader::Error;
use ruffle_core::socket::{SocketAction, SocketHandle};
use ruffle_core::swf::Encoding;
use std::borrow::Cow;
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;
use url::{ParseError, Url, form_urlencoded};

pub struct Navigator {
    pub host: Arc<Host>,

    /// The page that the game belongs to.
    pub page: Url,
}

impl NavigatorBackend for Navigator {
    fn navigate_to_url(
        &self,
        url: &str,
        target: &str,
        vars_method: Option<(NavigationMethod, IndexMap<String, String>)>,
    ) {
        let Ok(mut url) = self.resolve_url(url) else {
            log::error!("Can't open a page with an invalid address");
            return;
        };
        let mut body = None;
        match vars_method {
            Some((NavigationMethod::Get, vars)) if !vars.is_empty() => {
                url.query_pairs_mut().extend_pairs(vars);
            }
            Some((NavigationMethod::Post, vars)) => {
                body = Some(form_urlencoded::Serializer::new(String::new()).extend_pairs(vars).finish());
            }
            _ => {}
        }
        self.host.app.navigate(url.as_str(), target, body.as_deref());
    }

    fn fetch(&self, request: Request) -> OwnedFuture<Box<dyn SuccessResponse>, ErrorResponse> {
        let url = match self.resolve_url(request.url()) {
            Ok(url) => url,
            Err(e) => return async_return(Err(create_fetch_error(request.url(), e))),
        };
        let events = self.host.fetch(url.as_str(), &request);
        Box::pin(async move {
            let error = match events.recv().await {
                Ok(Fetched::Response { status, url, content_type, length, redirected }) => {
                    if (200..300).contains(&status) {
                        let response = Response { status, url, content_type, length, redirected, events };
                        return Ok(Box::new(response) as Box<dyn SuccessResponse>);
                    }
                    let message = format!("HTTP status is not ok, got {status}");
                    return Err(ErrorResponse {
                        url,
                        error: Error::HttpNotOk(message, status, redirected, length.unwrap_or_default()),
                    });
                }
                Ok(Fetched::Failed(error)) => error,
                _ => "There was no response".to_string(),
            };
            Err(ErrorResponse { url: url.into(), error: Error::FetchError(error) })
        })
    }

    fn resolve_url(&self, url: &str) -> Result<Url, ParseError> {
        self.page.join(url)
    }

    fn spawn_future(&mut self, future: OwnedFuture<(), Error>) {
        let future = async move {
            if let Err(e) = future.await {
                log::error!("Task failed: {e}");
            }
        };
        let sender = self.host.sender.clone();
        let schedule = move |task| {
            if let Err(error) = sender.send(Message::Task(task)) {
                // The player has ended. Its tasks can't be dropped on any other thread.
                std::mem::forget(error);
            }
        };
        let (task, handle) = async_task::spawn_local(future, schedule);
        handle.detach();
        task.schedule();
    }

    fn pre_process_url(&self, url: Url) -> Url {
        url
    }

    fn connect_socket(
        &mut self,
        host: String,
        port: u16,
        timeout: Duration,
        handle: SocketHandle,
        receiver: Receiver<Vec<u8>>,
        sender: Sender<SocketAction>,
    ) {
        sockets::connect(self.host.clone(), host, port, timeout, handle, receiver, sender);
    }
}

struct Response {
    status: u16,
    url: String,
    content_type: Option<String>,
    length: Option<u64>,
    redirected: bool,
    events: Receiver<Fetched>,
}

async fn next_chunk(events: &Receiver<Fetched>) -> Result<Option<Vec<u8>>, Error> {
    match events.recv().await {
        Ok(Fetched::Data(data)) => Ok(Some(data)),
        Ok(Fetched::Failed(error)) => Err(Error::FetchError(error)),
        _ => Ok(None),
    }
}

/// How much can be allocated on the strength of response headers alone, across all downloads. A larger file
/// can still grow as its chunks arrive. The reservation ends with the download, even if its task is cancelled.
const MAX_AHEAD: usize = 64 << 20;
static AHEAD: AtomicUsize = AtomicUsize::new(0);

struct Reservation(usize);

impl Reservation {
    fn for_body(body: &mut Vec<u8>, length: Option<u64>) -> Option<Self> {
        let size = usize::try_from(length?).ok()?;
        if size <= body.capacity() || size > MAX_AHEAD {
            return None;
        }
        let extra = size - body.len();
        AHEAD.try_update(Ordering::Relaxed, Ordering::Relaxed, |n| (n + extra <= MAX_AHEAD).then_some(n + extra)).ok()?;
        let reservation = Self(extra);
        body.try_reserve_exact(extra).ok()?;
        Some(reservation)
    }
}

impl Drop for Reservation {
    fn drop(&mut self) {
        AHEAD.fetch_sub(self.0, Ordering::Relaxed);
    }
}

impl SuccessResponse for Response {
    fn url(&self) -> Cow<'_, str> {
        Cow::Borrowed(&self.url)
    }

    fn set_url(&mut self, url: String) {
        self.url = url;
    }

    fn body(self: Box<Self>) -> OwnedFuture<Vec<u8>, Error> {
        Box::pin(async move {
            // Most files fit in the first chunk. For larger ones, release each chunk as it arrives rather than
            // keeping a second copy of the entire file.
            let Some(mut body) = next_chunk(&self.events).await? else { return Ok(Vec::new()) };
            let Some(mut data) = next_chunk(&self.events).await? else { return Ok(body) };
            let _reservation = Reservation::for_body(&mut body, self.length);
            loop {
                body.try_reserve(data.len()).map_err(|_| Error::FetchError("Not enough memory for the download".into()))?;
                body.extend_from_slice(&data);
                drop(data);
                let Some(next) = next_chunk(&self.events).await? else { break };
                data = next;
            }
            // A file of unknown size can stay with the movie for a long time.
            if body.capacity() - body.len() > (body.len() / 4).max(64 << 10) {
                body.shrink_to_fit();
            }
            Ok(body)
        })
    }

    fn text_encoding(&self) -> Option<&'static Encoding> {
        self.content_type.as_deref().and_then(get_encoding)
    }

    fn status(&self) -> u16 {
        self.status
    }

    fn redirected(&self) -> bool {
        self.redirected
    }

    fn next_chunk(&mut self) -> OwnedFuture<Option<Vec<u8>>, Error> {
        let events = self.events.clone();
        Box::pin(async move { next_chunk(&events).await })
    }

    fn expected_length(&self) -> Result<Option<u64>, Error> {
        Ok(self.length)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::task::{Context, Poll, Waker};

    fn download(length: Option<u64>, chunks: impl Iterator<Item = Fetched>) -> Result<Vec<u8>, Error> {
        let (sender, events) = async_channel::unbounded();
        let mut body = Box::new(Response { status: 200, url: String::new(), content_type: None, length, redirected: false, events }).body();
        let mut context = Context::from_waker(Waker::noop());
        for chunk in chunks {
            sender.try_send(chunk).unwrap();
            if let Poll::Ready(result) = body.as_mut().poll(&mut context) {
                return result;
            }
        }
        drop(sender);
        match body.as_mut().poll(&mut context) {
            Poll::Ready(result) => result,
            Poll::Pending => panic!("the download has ended"),
        }
    }

    #[test]
    fn the_body_is_what_arrived_not_the_advertised_size() {
        for length in [None, Some(0), Some(6), Some(80), Some(u64::MAX)] {
            let chunks = [vec![1, 2], vec![], vec![3], vec![4, 5, 6]].into_iter().map(Fetched::Data);
            assert_eq!(download(length, chunks).unwrap(), [1, 2, 3, 4, 5, 6]);
        }
        assert!(download(None, std::iter::empty()).unwrap().is_empty());
        let failed = [Fetched::Data(vec![1, 2]), Fetched::Failed("stopped".into())];
        assert!(download(Some(4), failed.into_iter()).is_err());
    }

    #[test]
    fn a_single_chunk_needs_no_copy() {
        let data = vec![9; 2000];
        let original = data.as_ptr();
        let body = download(None, std::iter::once(Fetched::Data(data))).unwrap();
        assert_eq!(original, body.as_ptr());
    }

    #[test]
    #[ignore = "run separately to measure process peak memory"]
    fn large_download() {
        let chunks = (0..1024).map(|i| Fetched::Data(vec![i as u8; 64 * 1024]));
        let body = download(Some(64 << 20), chunks).unwrap();
        assert_eq!(body.len(), 64 << 20);
        for (i, data) in body.chunks(64 * 1024).enumerate() {
            assert!(data.iter().all(|b| *b == i as u8));
        }
        let mut peak = 0;
        let no = std::ptr::null_mut;
        // SAFETY: Only the process's peak working set is requested.
        unsafe { libmimalloc_sys::mi_process_info(no(), no(), no(), no(), &mut peak, no(), no(), no()) };
        println!("64 MiB response, peak RSS: {} KiB", peak >> 10);
    }
}
